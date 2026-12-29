package dev.bullvane.engineservice;

import dev.bullvane.engine.CancelReason;
import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.HaltReason;
import dev.bullvane.engine.EngineSnapshot;
import dev.bullvane.engine.MatchingEngine;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.RejectReason;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.CommandMessage;
import dev.bullvane.protocol.EngineEvent;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Level;
import dev.bullvane.protocol.SnapshotMessage;
import dev.bullvane.protocol.Topics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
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
 * <p><b>Recovery.</b> Every {@code snapshotEvery} commands the worker adds a snapshot of its books to the
 * batch's transaction, so a snapshot commits together with the consumer offset it reflects. On start it
 * loads the latest snapshot at or below the committed offset, checks every book against the state hash
 * recorded with it, and replays only the commands after it, producing nothing (those events are already
 * published). Without a usable snapshot it replays the whole log. The engine is deterministic, so either
 * way it rebuilds exactly the books that existed.
 */
final class PartitionWorker implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(PartitionWorker.class);
    static final long STALL_MILLIS = 30_000;
    static final String GROUP = "bullvane-engine";

    private final int partition;
    private final TopicPartition commands;
    private final String bootstrap;
    private final Map<String, MatchingEngine> engines = new HashMap<>();
    private final Map<String, DepthTracker> depth = new HashMap<>();
    private final SwitchSink sink = new SwitchSink();
    private final Map<String, SymbolStatus> status;
    private volatile KafkaConsumer<String, byte[]> consumer;
    private volatile boolean running = true;
    private volatile boolean killed;
    private volatile String state = "STARTING";
    private volatile long replayed;
    private volatile long rebuildMillis;

    private final Timer matchTimer;
    private final Timer commitTimer;
    private final Counter commandCounter;
    private volatile long lag;
    private final Counter restarts;

    private final EngineService.Options options;
    private int sinceSnapshot;
    private volatile long restoredFromOffset = -1;
    private final Counter snapshots;
    private final Timer snapshotTimer;

    PartitionWorker(int partition, String bootstrap, Map<String, SymbolStatus> status, MeterRegistry metrics,
                    EngineService.Options options) {
        this.options = options;
        this.snapshots = metrics.counter("engine.snapshots", "partition", Integer.toString(partition));
        this.snapshotTimer = Timer.builder("engine.snapshot.write").tag("partition", Integer.toString(partition))
                .register(metrics);
        String p = Integer.toString(partition);
        // Matching takes well under a microsecond, so the histogram starts at 100 ns.
        this.matchTimer = Timer.builder("engine.match").description("matching one command, in the engine only")
                .tag("partition", p).publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofNanos(100)).maximumExpectedValue(Duration.ofMillis(50)).register(metrics);
        this.commitTimer = Timer.builder("engine.txn.commit").description("send offsets + commit, per batch")
                .tag("partition", p).publishPercentileHistogram().register(metrics);
        this.commandCounter = metrics.counter("engine.commands", "partition", p);
        this.restarts = metrics.counter("engine.worker.restarts", "partition", p);
        Gauge.builder("engine.consumer.lag", this, w -> w.lag).description("commands waiting on this partition")
                .tag("partition", p).register(metrics);
        this.partition = partition;
        this.commands = new TopicPartition(Topics.COMMANDS, partition);
        this.bootstrap = bootstrap;
        this.status = status;
    }

    @Override
    /**
     * Supervises the partition: runs it, and if it fails for any reason other than being fenced or stopped,
     * starts again from scratch (new clients, books rebuilt from the log) after a backoff of 1, 2, 4 ... 30 s.
     * Rebuilding is always safe: the log is the source of truth and nothing uncommitted was ever published.
     */
    public void run() {
        long backoff = 1_000;
        while (running) {
            long started = System.currentTimeMillis();
            runOnce();
            if (!"FAILED".equals(state) || !running) {
                return;                                    // stopped, or fenced: another instance owns it now
            }
            if (System.currentTimeMillis() - started > 60_000) {
                backoff = 1_000;                           // it ran fine for a while: start the backoff over
            }
            restarts.increment();
            log.warn("partition {}: restarting in {} ms", partition, backoff);
            state = "RESTARTING";
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            backoff = Math.min(backoff * 2, 30_000);
        }
    }

    private void runOnce() {
        try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(consumerProps());
             KafkaProducer<String, byte[]> producer = new KafkaProducer<>(producerProps())) {
            consumer = c;
            c.assign(List.of(commands));
            initTransactions(producer);           // fences any older instance with the same transactional id
            rebuild(c);
            long lastProgress = System.currentTimeMillis();
            long lastStallCheck = lastProgress;
            long suspectAt = -1;
            while (running) {
                ConsumerRecords<String, byte[]> batch = c.poll(Duration.ofMillis(100));
                long now = System.currentTimeMillis();
                if (!batch.isEmpty()) {
                    processBatch(c, producer, batch);
                    lastProgress = now;
                    suspectAt = -1;
                } else if (now - lastProgress > STALL_MILLIS && now - lastStallCheck > STALL_MILLIS / 3) {
                    lastStallCheck = now;
                    suspectAt = stallCheck(c, suspectAt);
                }
                lag = c.currentLag(commands).orElse(0);
            }
        } catch (WakeupException e) {
            // stop() or kill() was called
        } catch (Killed e) {
            // kill(): died mid-batch with the transaction still open, as a crash would
        } catch (RuntimeException e) {
            if (fenced(e)) {
                state = "FENCED";
                log.warn("partition {}: fenced by a newer engine instance, stopping", partition);
            } else {
                state = "FAILED";
                log.error("partition {}: engine failed", partition, e);
            }
        } finally {
            if (killed) {
                state = "KILLED";
            } else if (!"FENCED".equals(state) && !"FAILED".equals(state)) {
                state = "STOPPED";
            }
        }
    }

    /**
     * A consumer can keep polling and get nothing after the broker restarts with a different log, its fetch
     * position left where the broker no longer serves it. An idle worker compares its position with the end
     * of the log; if they differ on two checks in a row with the position unchanged, it fails so the
     * supervisor rebuilds it from the snapshot and the log. Returns the suspect position, or -1 if healthy.
     */
    private long stallCheck(KafkaConsumer<String, byte[]> c, long suspectAt) {
        long end = c.endOffsets(Set.of(commands)).get(commands);
        long position = c.position(commands);
        if (position == end) {
            return -1;
        }
        if (position == suspectAt) {
            throw new IllegalStateException("partition " + partition + " stalled at offset " + position
                    + " while the log ends at " + end);
        }
        return position;
    }

    private void processBatch(KafkaConsumer<String, byte[]> c, KafkaProducer<String, byte[]> producer,
                              ConsumerRecords<String, byte[]> batch) {
        producer.beginTransaction();
        try {
            EngineEvent.Collector collector = new EngineEvent.Collector();
            sink.target = collector;
            for (ConsumerRecord<String, byte[]> r : batch) {
                CommandMessage cmd = Codec.command(r.value());
                MatchingEngine engine = engines.computeIfAbsent(cmd.symbol(), this::newEngine);
                long t0 = System.nanoTime();
                boolean applied = engine.process(cmd.seq(), r.timestamp(), cmd.toCommand());
                matchTimer.record(System.nanoTime() - t0, java.util.concurrent.TimeUnit.NANOSECONDS);
                commandCounter.increment();
                if (applied) {
                    sinceSnapshot++;
                    List<Level> book = depth.computeIfAbsent(cmd.symbol(), s -> new DepthTracker()).diff(engine.book());
                    producer.send(new ProducerRecord<>(Topics.EVENTS, partition, cmd.symbol(),
                            Codec.encode(new EventsMessage(cmd.symbol(), cmd.seq(), collector.drain(), book))));
                }
                // A duplicate (seq already applied, e.g. the order service re-published after a crash) produces nothing.
            }
            sink.target = EventSink.NOOP;
            if (killed) {
                throw new Killed();            // the events were sent but never committed: readers will never see them
            }
            if (sinceSnapshot >= options.snapshotEvery()) {
                writeSnapshot(producer, c.position(commands));
            }
            long c0 = System.nanoTime();
            producer.sendOffsetsToTransaction(Map.of(commands, new OffsetAndMetadata(c.position(commands))), c.groupMetadata());
            producer.commitTransaction();
            commitTimer.record(System.nanoTime() - c0, java.util.concurrent.TimeUnit.NANOSECONDS);
            publishStatus();
        } catch (WakeupException e) {
            throw e;                           // stopping: leave the transaction for the next owner to abort
        } catch (KafkaException e) {
            if (fenced(e)) {
                throw e;                       // a newer instance owns this partition now: stop, don't retry
            }
            // The books are now ahead of what was committed. Abort, and rebuild from the log.
            log.warn("partition {}: transaction failed ({}), aborting and rebuilding", partition, e.toString());
            producer.abortTransaction();
            rebuild(c);
        }
    }

    /**
     * Registers the transactional id, fencing older instances. Kafka documents a timeout here as retriable:
     * calling again continues the same attempt. A cold broker can take longer than {@code max.block.ms}.
     */
    private void initTransactions(KafkaProducer<String, byte[]> producer) {
        while (true) {
            try {
                producer.initTransactions();
                return;
            } catch (org.apache.kafka.common.errors.TimeoutException e) {
                if (!running) {
                    throw new WakeupException();
                }
                log.info("partition {}: waiting for the transaction coordinator", partition);
            }
        }
    }

    /**
     * True if the failure means another instance took over. The client reports this either directly or
     * wrapped (for example "cannot execute transactional method because we are in an error state").
     */
    static boolean fenced(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ProducerFencedException || t instanceof InvalidProducerEpochException) {
                return true;
            }
        }
        return false;
    }

    private MatchingEngine newEngine(String symbol) {
        return new MatchingEngine(symbol, sink, options.bandBps(), options.bandWindowMillis());
    }

    /** Adds a snapshot of every book on this partition, as of {@code offset}, to the open transaction. */
    private void writeSnapshot(KafkaProducer<String, byte[]> producer, long offset) {
        long t0 = System.nanoTime();
        List<EngineSnapshot> all = engines.values().stream().map(MatchingEngine::snapshot).toList();
        producer.send(new ProducerRecord<>(Topics.SNAPSHOTS, partition, SnapshotMessage.key(partition),
                Codec.encode(new SnapshotMessage(partition, offset, all))));
        sinceSnapshot = 0;
        snapshots.increment();
        snapshotTimer.record(System.nanoTime() - t0, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    /**
     * The newest committed snapshot of this partition taken at or before {@code upTo}, or null. Compaction
     * keeps only the latest few, so reading the whole partition is cheap.
     */
    private SnapshotMessage latestSnapshot(long upTo) {
        TopicPartition tp = new TopicPartition(Topics.SNAPSHOTS, partition);
        Properties p = consumerProps();
        p.remove(ConsumerConfig.GROUP_ID_CONFIG);
        p.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, "16777216");
        try (KafkaConsumer<String, byte[]> sc = new KafkaConsumer<>(p)) {
            sc.assign(List.of(tp));
            sc.seekToBeginning(List.of(tp));
            long end = sc.endOffsets(List.of(tp)).get(tp);
            SnapshotMessage best = null;
            while (sc.position(tp) < end) {
                for (ConsumerRecord<String, byte[]> r : sc.poll(Duration.ofMillis(200))) {
                    SnapshotMessage s = Codec.snapshot(r.value());
                    if (s.offset() <= upTo && (best == null || s.offset() >= best.offset())) {   // later record wins
                        best = s;
                    }
                }
            }
            return best;
        }
    }

    /** Restores the books from the latest usable snapshot; returns the offset to replay from (0: none usable). */
    private long restoreSnapshot(long upTo) {
        if (!options.restoreFromSnapshots() || upTo == 0) {
            return 0;
        }
        SnapshotMessage s = latestSnapshot(upTo);
        if (s == null) {
            return 0;
        }
        try {
            for (EngineSnapshot e : s.engines()) {
                engines.put(e.symbol(), MatchingEngine.restore(e, sink));
            }
            return s.offset();
        } catch (RuntimeException e) {
            log.warn("partition {}: snapshot at offset {} is unusable ({}), replaying the whole log", partition, s.offset(), e.getMessage());
            engines.clear();
            return 0;
        }
    }

    /** Restores the latest snapshot, then replays commands up to the committed offset, producing nothing. */
    private void rebuild(KafkaConsumer<String, byte[]> c) {
        state = "REBUILDING";
        long started = System.nanoTime();
        engines.clear();
        depth.clear();
        sink.target = EventSink.NOOP;
        sinceSnapshot = 0;
        OffsetAndMetadata committed = c.committed(Set.of(commands)).get(commands);
        long upTo = committed == null ? 0 : committed.offset();
        long from = restoreSnapshot(upTo);
        restoredFromOffset = from > 0 ? from : -1;
        long count = 0;
        c.seek(commands, from);
        while (c.position(commands) < upTo) {
            for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(200))) {
                if (r.offset() >= upTo) {
                    break;
                }
                CommandMessage cmd = Codec.command(r.value());
                engines.computeIfAbsent(cmd.symbol(), this::newEngine).process(cmd.seq(), r.timestamp(), cmd.toCommand());
                count++;
            }
        }
        c.seek(commands, upTo);
        engines.forEach((symbol, e) -> {
            DepthTracker t = new DepthTracker();
            t.reset(e.book());                // already published before the crash: report only what changes next
            depth.put(symbol, t);
        });
        replayed = count;
        // The tail just replayed is not covered by any snapshot yet. Count it, so a long tail is snapshotted by
        // the first batch after going live instead of being replayed again by every restart until then.
        sinceSnapshot = (int) Math.min(count, Integer.MAX_VALUE);
        rebuildMillis = (System.nanoTime() - started) / 1_000_000;
        state = "LIVE";
        publishStatus();
        log.info("partition {}: rebuilt {} book(s) from {} + {} commands (offset {}) in {} ms{}", partition, engines.size(),
                from > 0 ? "snapshot at " + from : "no snapshot", count, upTo, rebuildMillis,
                engines.isEmpty() ? "" : ", state " + hashes());
    }

    private String hashes() {
        StringBuilder sb = new StringBuilder();
        engines.forEach((s, e) -> sb.append(s).append('=').append(Long.toHexString(e.stateHash())).append(' '));
        return sb.toString().trim();
    }

    private void publishStatus() {
        engines.forEach((symbol, e) -> status.put(symbol, new SymbolStatus(symbol, partition, e.lastSeq(),
                e.book().orderCount(), e.book().bestBid(), e.book().bestAsk(), e.book().lastTradeId(),
                Long.toHexString(e.stateHash()), e.book().halted(), e.book().referencePrice())));
    }

    /**
     * Simulates a hard crash for chaos tests and demos: the worker stops wherever it is. A batch in progress
     * is abandoned with its Kafka transaction still open, exactly what {@code kill -9} would leave behind;
     * the next owner's {@code initTransactions} aborts it.
     */
    void kill() {
        killed = true;
        stop();
    }

    private static final class Killed extends RuntimeException {
        Killed() {
            super("killed", null, false, false);
        }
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

    long restarts() {
        return (long) restarts.count();
    }

    String state() {
        return state;
    }

    long replayed() {
        return replayed;
    }

    long restoredFromOffset() {
        return restoredFromOffset;
    }

    long snapshotsWritten() {
        return (long) snapshots.count();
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
        // Blocking calls (commit, send offsets) give up after 5 s instead of 60 s. A fenced producer can otherwise
        // sit in commitTransaction waiting on a response that never completes; this way it fails fast and stops.
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000");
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

        @Override
        public void halted(long seq, HaltReason reason, long referencePrice, long triggerPrice) {
            target.halted(seq, reason, referencePrice, triggerPrice);
        }

        @Override
        public void resumed(long seq, long referencePrice) {
            target.resumed(seq, referencePrice);
        }
    }
}
