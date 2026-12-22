package dev.bullvane.oms.exchange;

import dev.bullvane.engine.Command;
import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.MatchingEngine;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.protocol.EngineEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Runs one matching engine per symbol, each on its own thread, fed from the outbox.
 *
 * <p>Phase 2 keeps everything in one process: the outbox table is the sequenced command log, and
 * this relay plays the part Kafka will play in phase 3. The shape is already the final one:
 * <ol>
 *   <li>Each worker reads committed commands for its symbol in sequence order.</li>
 *   <li>The engine matches; its events for that command are buffered.</li>
 *   <li>{@link Settlement} applies them in one transaction with the new settled sequence.</li>
 * </ol>
 * <b>Recovery.</b> On start, and after any settlement failure, the worker throws its engine away
 * and rebuilds the book by replaying every command up to the last settled sequence without
 * settling (the results are already in the database), then carries on from there. Because the
 * engine is deterministic, the rebuilt book is the one that existed before.
 */
@Component
@ConditionalOnProperty(name = "bullvane.exchange.mode", havingValue = "embedded", matchIfMissing = true)
public class OutboxRelay implements CommandBus {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH = 500;          // also the largest group-commit batch

    public record EngineStatus(String symbol, long lastSeq, long settledSeq, int restingOrders, long bestBid,
                               long bestAsk, long stateHash, long rebuilds) {
    }

    private final JdbcClient db;
    private final Settlement settlement;
    private final long pollNanos;
    private final BullvaneProperties.Breaker breaker;
    private final Map<String, Worker> workers = new ConcurrentHashMap<>();
    private volatile boolean running;

    OutboxRelay(JdbcClient db, Settlement settlement, BullvaneProperties props) {
        this.db = db;
        this.settlement = settlement;
        this.pollNanos = props.outbox().pollIntervalMs() * 1_000_000L;
        this.breaker = props.breaker();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        running = true;
        for (String symbol : db.sql("SELECT symbol FROM symbols ORDER BY symbol").query(String.class).list()) {
            Worker w = new Worker(symbol);
            workers.put(symbol, w);
            w.thread = Thread.ofPlatform().name("engine-" + symbol).daemon().start(w::run);
        }
        log.info("Started {} engine threads", workers.size());
    }

    @PreDestroy
    public void stop() throws InterruptedException {
        running = false;
        for (Worker w : workers.values()) {
            LockSupport.unpark(w.thread);
        }
        for (Worker w : workers.values()) {
            w.thread.join(5_000);
        }
    }

    @Override
    public void wake() {
        for (Worker w : workers.values()) {
            if (w.thread != null) {
                LockSupport.unpark(w.thread);
            }
        }
    }

    public List<EngineStatus> status() {
        return workers.values().stream().map(Worker::status).sorted((a, b) -> a.symbol().compareTo(b.symbol())).toList();
    }

    /** Test and demo hook: makes a symbol's engine forget its book and rebuild it from the log. */
    public void crash(String symbol) {
        Worker w = workers.get(symbol);
        if (w != null) {
            w.crashRequested = true;
            LockSupport.unpark(w.thread);
        }
    }

    private final class Worker {
        final String symbol;
        Thread thread;
        volatile MatchingEngine engine;
        final SwitchSink sink = new SwitchSink();
        volatile boolean crashRequested;
        volatile long rebuilds;

        Worker(String symbol) {
            this.symbol = symbol;
        }

        void run() {
            boolean healthy = false;
            while (running) {
                try {
                    if (!healthy || crashRequested) {
                        crashRequested = false;
                        rebuild();
                        healthy = true;
                    }
                    if (pump() == 0) {
                        LockSupport.parkNanos(pollNanos);
                    }
                } catch (RuntimeException e) {
                    healthy = false;
                    log.error("engine-{} failed, rebuilding from the log", symbol, e);
                    LockSupport.parkNanos(500_000_000L);
                }
            }
        }

        /** Replays commands up to the last settled sequence into a fresh engine, without settling. */
        void rebuild() {
            long started = System.nanoTime();
            sink.target = EventSink.NOOP;
            MatchingEngine fresh = new MatchingEngine(symbol, sink, breaker.bandBps(), breaker.windowMillis());
            long settled = settlement.appliedSeq(symbol);
            long from = 0;
            int replayed = 0;
            while (true) {
                List<Row> rows = read(from, settled, BATCH);
                for (Row r : rows) {
                    fresh.process(r.seq, r.time, r.command());
                    from = r.seq;
                    replayed++;
                }
                if (rows.size() < BATCH) {
                    break;
                }
            }
            engine = fresh;
            rebuilds++;
            log.info("engine-{} rebuilt: replayed {} commands up to seq {} in {} ms, state hash {}",
                    symbol, replayed, settled, (System.nanoTime() - started) / 1_000_000, Long.toHexString(fresh.stateHash()));
        }

        /** Matches and settles the next batch of commands. Returns how many were processed. */
        int pump() {
            MatchingEngine e = engine;
            List<Row> rows = read(e.lastSeq() < 0 ? 0 : e.lastSeq(), Long.MAX_VALUE, BATCH);
            List<Settlement.Settled> batch = new java.util.ArrayList<>(rows.size());
            for (Row r : rows) {
                EngineEvent.Collector collector = new EngineEvent.Collector();
                sink.target = collector;
                e.process(r.seq, r.time, r.command());
                sink.target = EventSink.NOOP;
                batch.add(new Settlement.Settled(r.seq, collector.drain()));
            }
            // If this throws, the engine is ahead of the database: run() rebuilds it from the log.
            settlement.apply(symbol, batch);
            return rows.size();
        }

        List<Row> read(long afterSeq, long upToSeq, int limit) {
            return db.sql("""
                            SELECT seq, command, order_id, user_id, side, tif, price_ticks, qty,
                                   (EXTRACT(EPOCH FROM created_at) * 1000)::bigint
                            FROM outbox WHERE symbol = ? AND seq > ? AND seq <= ? ORDER BY seq LIMIT ?""")
                    .params(symbol, afterSeq, upToSeq, limit)
                    .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                            rs.getString(5), rs.getString(6), rs.getLong(7), rs.getLong(8), rs.getLong(9)))
                    .list();
        }

        EngineStatus status() {
            MatchingEngine e = engine;
            if (e == null) {
                return new EngineStatus(symbol, -1, -1, 0, 0, 0, 0, rebuilds);
            }
            return new EngineStatus(symbol, e.lastSeq(), settlement.appliedSeq(symbol), e.book().orderCount(),
                    e.book().bestBid(), e.book().bestAsk(), e.stateHash(), rebuilds);
        }
    }

    /** {@code time}: when the command was written to the outbox, which the engine's circuit breaker uses. */
    private record Row(long seq, String type, long orderId, long userId, String side, String tif, long price, long qty,
                       long time) {
        Command command() {
            return switch (type) {
                case "CANCEL" -> new Command.CancelOrder(orderId, userId);
                case "HALT" -> new Command.Halt();
                case "RESUME" -> new Command.Resume();
                // MARKET orders were already turned into protected IOC/FOK limits by the order service.
                default -> new Command.NewOrder(orderId, userId, Side.valueOf(side), OrderType.LIMIT, TimeInForce.valueOf(tif), price, qty);
            };
        }
    }
}
