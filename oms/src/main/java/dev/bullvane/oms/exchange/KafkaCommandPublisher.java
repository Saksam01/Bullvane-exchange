package dev.bullvane.oms.exchange;

import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.CommandMessage;
import dev.bullvane.protocol.Topics;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Transactional outbox relay: publishes committed commands to {@value Topics#COMMANDS}, each symbol to its
 * own partition, in sequence order, then marks them published.
 *
 * <p>At least once: if this process dies after Kafka acknowledged a batch but before the rows were marked,
 * the batch is sent again on restart. That is harmless, because the engine ignores any sequence number it
 * has already applied.
 */
@Component
@ConditionalOnProperty(name = "bullvane.exchange.mode", havingValue = "kafka")
class KafkaCommandPublisher implements CommandBus {

    private static final Logger log = LoggerFactory.getLogger(KafkaCommandPublisher.class);

    private final JdbcClient db;
    private final BullvaneProperties.Exchange cfg;
    private final long pollNanos;
    private volatile boolean running;
    private Thread thread;

    KafkaCommandPublisher(JdbcClient db, BullvaneProperties props) {
        this.db = db;
        this.cfg = props.exchange();
        this.pollNanos = props.outbox().pollIntervalMs() * 1_000_000L;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        Topics.ensure(cfg.kafkaBootstrap());
        running = true;
        thread = Thread.ofPlatform().name("outbox-publisher").daemon().start(this::run);
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        if (thread != null) {
            LockSupport.unpark(thread);
            thread.join(5_000);
        }
    }

    @Override
    public void wake() {
        if (thread != null) {
            LockSupport.unpark(thread);
        }
    }

    private record Row(long id, CommandMessage message, long time) {
    }

    private void run() {
        Map<String, Integer> partitions = db.sql("SELECT symbol, partition_no FROM symbols")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getInt(2))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(props())) {
            while (running) {
                try {
                    if (publishBatch(producer, partitions) == 0) {
                        LockSupport.parkNanos(pollNanos);
                    }
                } catch (RuntimeException e) {
                    log.error("outbox publish failed, retrying", e);
                    LockSupport.parkNanos(1_000_000_000L);
                }
            }
        }
    }

    private int publishBatch(KafkaProducer<String, byte[]> producer, Map<String, Integer> partitions) {
        List<Row> rows = db.sql("""
                        SELECT id, symbol, seq, command, order_id, user_id, side, tif, price_ticks, qty,
                               (EXTRACT(EPOCH FROM created_at) * 1000)::bigint
                        FROM outbox WHERE published_at IS NULL ORDER BY symbol, seq LIMIT 1000""")
                .query((rs, n) -> {
                    String side = rs.getString(7);
                    String tif = rs.getString(8);
                    return new Row(rs.getLong(1), new CommandMessage(rs.getString(2), rs.getLong(3), rs.getString(4),
                            rs.getLong(5), rs.getLong(6), side == null ? null : Side.valueOf(side),
                            tif == null ? null : TimeInForce.valueOf(tif), rs.getLong(9), rs.getLong(10)), rs.getLong(11));
                })
                .list();
        if (rows.isEmpty()) {
            return 0;
        }
        List<Future<RecordMetadata>> acks = new ArrayList<>(rows.size());
        for (Row r : rows) {
            CommandMessage m = r.message();
            // The record's timestamp is the command's time for the engine's circuit breaker: when the command
            // was written to the outbox, so a re-publish after a crash carries the same time.
            acks.add(producer.send(new ProducerRecord<>(Topics.COMMANDS, partitions.get(m.symbol()), r.time(), m.symbol(), Codec.encode(m))));
        }
        producer.flush();
        try {
            for (Future<RecordMetadata> f : acks) {
                f.get();                          // throws if Kafka did not take it: rows stay unpublished
            }
        } catch (Exception e) {
            throw new IllegalStateException("Kafka rejected a command", e);
        }
        Long[] ids = rows.stream().map(Row::id).toArray(Long[]::new);
        db.sql("UPDATE outbox SET published_at = now() WHERE id = ANY(?)").param(ids).update();
        return rows.size();
    }

    private Properties props() {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, cfg.kafkaBootstrap());
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");      // no duplicates or reordering on retry
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "1");
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        return p;
    }
}
