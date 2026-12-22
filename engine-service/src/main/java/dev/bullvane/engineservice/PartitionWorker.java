package dev.bullvane.engineservice;

import dev.bullvane.engine.CancelReason;
import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.MatchingEngine;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.RejectReason;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.CommandMessage;
import dev.bullvane.protocol.EngineEvent;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Topics;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.InvalidProducerEpochException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns one partition of the command log, and therefore the books of the symbols on it. One thread,
 * no locks.
 *
 * <p><b>Exactly once.</b> Each poll is handled in one Kafka transaction: the events for every command
 * and the new consumer offset commit together or not at all. If this process dies mid-batch, the
 * transaction aborts, consumers reading {@code read_committed} never see its events, and the next
 * owner starts from the last committed offset.
 *
 * <p><b>Fencing.</b> The transactional id is fixed per partition. When a new instance starts it calls
 * {@code initTransactions}, which bumps the producer epoch; a still-running old instance (a "zombie")
 * then gets {@link ProducerFencedException} on its next write and stops. Two engines can never both
 * publish for the same symbol.
 *
 * <p><b>Recovery.</b> On start the worker replays the command log from the beginning up to the committed
 * offset without producing anything (those events are already published). The engine is deterministic, so
 * this rebuilds exactly the books that existed. Snapshots, to bound replay time, come in phase 5.
 */
final class PartitionWorker implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(PartitionWorker.class);
    static final String GROUP = "bullvane-engine";

    private final int partition;
    private final TopicPartition commands;
    private final String bootstrap;
    private final Map<String, MatchingEngine> engines = new HashMap<>();
    private final SwitchSink sink = new SwitchSink();
    private final Map<String, SymbolStatus> status;
    private volatile KafkaConsumer<String, byte[]> consumer;
    private volatile boolean running = true;
    private volatile String state = "STARTING";
    private volatile long replayed;
    private volatile long rebuildMillis;

    PartitionWorker(int partition, String bootstrap, Map<String, SymbolStatus> status) {
        this.partition = partition;
        this.commands = new TopicPartition(Topics.COMMANDS, partition);
        this.bootstrap = bootstrap;
        this.status = status;
    }

    @Override
    public void run() {
        try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(consumerProps());
             KafkaProducer<String, byte[]> producer = new KafkaProducer<>(producerProps())) {
            consumer = c;
            c.assign(List.of(commands));
            producer.initTransactions();          // fences any older instance with the same transactional id
            rebuild(c);
            state = "LIVE";
            while (running) {
                ConsumerRecords<String, byte[]> batch = c.poll(Duration.ofMillis(100));
                if (!batch.isEmpty()) {
                    processBatch(c, producer, batch);
                }
            }
        } catch (ProducerFencedException | InvalidProducerEpochException e) {
            state = "FENCED";
            log.warn("partition {}: fenced by a newer engine instance, stopping", partition);
        } catch (WakeupException e) {
            // stop() was called
        } catch (RuntimeException e) {
            state = "FAILED";
            log.error("partition {}: engine failed", partition, e);
        } finally {
            if (!"FENCED".equals(state) && !"FAILED".equals(state)) {
                state = "STOPPED";
            }
        }
    }

    private void processBatch(KafkaConsumer<String, byte[]> c, KafkaProducer<String, byte[]> producer,
                              ConsumerRecords<String, byte[]> batch) {
        producer.beginTransaction();
        try {
            EngineEvent.Collector collector = new EngineEvent.Collector();
            sink.target = collector;
            for (ConsumerRecord<String, byte[]> r : batch) {
                CommandMessage cmd = Codec.command(r.value());
                MatchingEngine engine = engines.computeIfAbsent(cmd.symbol(), s -> new MatchingEngine(s, sink));
                if (engine.process(cmd.seq(), cmd.toCommand())) {
                    producer.send(new ProducerRecord<>(Topics.EVENTS, partition, cmd.symbol(),
                            Codec.encode(new EventsMessage(cmd.symbol(), cmd.seq(), collector.drain()))));
                }
                // A duplicate (seq already applied, e.g. the order service re-published after a crash) produces nothing.
            }
            sink.target = EventSink.NOOP;
            producer.sendOffsetsToTransaction(Map.of(commands, new OffsetAndMetadata(c.position(commands))), c.groupMetadata());
            producer.commitTransaction();
            publishStatus();
        } catch (ProducerFencedException | InvalidProducerEpochException e) {
            throw e;
        } catch (KafkaException e) {
            // The books are now ahead of what was committed. Abort, and rebuild from the log.
            log.warn("partition {}: transaction failed ({}), aborting and rebuilding", partition, e.toString());
            producer.abortTransaction();
            rebuild(c);
        }
    }

    /** Replays commands [0, committed offset) into fresh books without producing anything. */
    private void rebuild(KafkaConsumer<String, byte[]> c) {
        state = "REBUILDING";
        long started = System.nanoTime();
        engines.clear();
        sink.target = EventSink.NOOP;
        OffsetAndMetadata committed = c.committed(Set.of(commands)).get(commands);
        long upTo = committed == null ? 0 : committed.offset();
        long count = 0;
        c.seek(commands, 0);
        while (c.position(commands) < upTo) {
            for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(200))) {
                if (r.offset() >= upTo) {
                    break;
                }
                CommandMessage cmd = Codec.command(r.value());
                engines.computeIfAbsent(cmd.symbol(), s -> new MatchingEngine(s, sink)).process(cmd.seq(), cmd.toCommand());
                count++;
            }
        }
        c.seek(commands, upTo);
        replayed = count;
        rebuildMillis = (System.nanoTime() - started) / 1_000_000;
        publishStatus();
        log.info("partition {}: rebuilt {} book(s) from {} commands (offset {}) in {} ms{}", partition, engines.size(),
                count, upTo, rebuildMillis, engines.isEmpty() ? "" : ", state " + hashes());
    }

    private String hashes() {
        StringBuilder sb = new StringBuilder();
        engines.forEach((s, e) -> sb.append(s).append('=').append(Long.toHexString(e.stateHash())).append(' '));
        return sb.toString().trim();
    }

    private void publishStatus() {
        engines.forEach((symbol, e) -> status.put(symbol, new SymbolStatus(symbol, partition, e.lastSeq(),
                e.book().orderCount(), e.book().bestBid(), e.book().bestAsk(), e.book().lastTradeId(),
                Long.toHexString(e.stateHash()))));
    }

    void stop() {
        running = false;
        KafkaConsumer<String, byte[]> c = consumer;
        if (c != null) {
            c.wakeup();
        }
    }

    int partition() {
        return partition;
    }

    String state() {
        return state;
    }

    long replayed() {
        return replayed;
    }

    long rebuildMillis() {
        return rebuildMillis;
    }

    private Properties consumerProps() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, GROUP);
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "500");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        return p;
    }

    private Properties producerProps() {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, "bullvane-engine-" + partition);
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "0");
        p.put(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG, "10000");
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        return p;
    }

    /** Forwards engine callbacks to a swappable target: NOOP during replay, a collector when live. */
    private static final class SwitchSink implements EventSink {
        EventSink target = EventSink.NOOP;

        @Override
        public void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif, long price, long qty) {
            target.accepted(seq, orderId, accountId, side, type, tif, price, qty);
        }

        @Override
        public void rejected(long seq, long orderId, RejectReason reason) {
            target.rejected(seq, orderId, reason);
        }

        @Override
        public void trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId,
                          long takerOrderId, long takerAccountId, Side takerSide, long makerRemaining, long takerRemaining) {
            target.trade(seq, tradeId, price, qty, makerOrderId, makerAccountId, takerOrderId, takerAccountId, takerSide,
                    makerRemaining, takerRemaining);
        }

        @Override
        public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
            target.cancelled(seq, orderId, remainingQty, reason);
        }

        @Override
        public void cancelRejected(long seq, long orderId, RejectReason reason) {
            target.cancelRejected(seq, orderId, reason);
        }
    }
}
