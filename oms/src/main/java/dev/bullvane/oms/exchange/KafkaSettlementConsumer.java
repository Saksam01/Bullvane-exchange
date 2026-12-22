package dev.bullvane.oms.exchange;

import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Topics;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Applies engine events from {@value Topics#EVENTS} to the database.
 *
 * <p>Reads {@code read_committed}, so events from an engine transaction that aborted are never seen.
 * Offsets are committed to Kafka only after the database transaction commits. If the process dies in
 * between, the events are delivered again and {@link Settlement} skips every sequence it has already
 * applied: at-least-once delivery, exactly-once effect.
 */
@Component
@ConditionalOnProperty(name = "bullvane.exchange.mode", havingValue = "kafka")
class KafkaSettlementConsumer {

    static final int CHUNK = 100;

    private static final Logger log = LoggerFactory.getLogger(KafkaSettlementConsumer.class);

    private final Settlement settlement;
    private final BullvaneProperties.Exchange cfg;
    private volatile KafkaConsumer<String, byte[]> consumer;
    private volatile boolean running;
    private Thread thread;

    KafkaSettlementConsumer(Settlement settlement, BullvaneProperties props) {
        this.settlement = settlement;
        this.cfg = props.exchange();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        Topics.ensure(cfg.kafkaBootstrap());
        running = true;
        thread = Thread.ofPlatform().name("settlement").daemon().start(this::run);
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        KafkaConsumer<String, byte[]> c = consumer;
        if (c != null) {
            c.wakeup();
        }
        if (thread != null) {
            thread.join(5_000);
        }
    }

    private void run() {
        try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(props())) {
            consumer = c;
            c.subscribe(List.of(Topics.EVENTS));
            while (running) {
                ConsumerRecords<String, byte[]> records = c.poll(Duration.ofMillis(100));
                if (records.isEmpty()) {
                    continue;
                }
                try {
                    // Records of one symbol are on one partition, so they arrive in sequence order. Settle in
                    // transactions of at most CHUNK commands: few enough that the account rows they lock are
                    // released quickly (orders being placed wait on those same rows), many enough that one
                    // commit covers many commands. A crash between chunks is safe: settlement skips anything
                    // at or below each symbol's applied sequence.
                    Map<String, List<Settlement.Settled>> chunk = new LinkedHashMap<>();
                    int inChunk = 0;
                    for (ConsumerRecord<String, byte[]> r : records) {
                        EventsMessage m = Codec.events(r.value());
                        chunk.computeIfAbsent(m.symbol(), s -> new ArrayList<>()).add(new Settlement.Settled(m.seq(), m.events()));
                        if (++inChunk == CHUNK) {
                            settlement.applyAll(chunk);
                            chunk = new LinkedHashMap<>();
                            inChunk = 0;
                        }
                    }
                    settlement.applyAll(chunk);
                    c.commitSync();
                } catch (RuntimeException e) {
                    if (e instanceof WakeupException) {
                        throw e;
                    }
                    log.error("settlement failed, will retry from the last committed offset", e);
                    rewind(c);
                    sleep();
                }
            }
        } catch (WakeupException e) {
            // stopping
        }
    }

    private static void rewind(KafkaConsumer<String, byte[]> c) {
        Map<TopicPartition, OffsetAndMetadata> committed = c.committed(c.assignment());
        for (TopicPartition tp : c.assignment()) {
            OffsetAndMetadata o = committed.get(tp);
            if (o == null) {
                c.seekToBeginning(List.of(tp));
            } else {
                c.seek(tp, o.offset());
            }
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Properties props() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, cfg.kafkaBootstrap());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "bullvane-settlement");
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "1000");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        return p;
    }
}
