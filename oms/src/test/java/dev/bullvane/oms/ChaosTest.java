package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engineservice.EngineService;
import dev.bullvane.engineservice.SymbolStatus;
import dev.bullvane.oms.api.Dtos.PlaceOrderRequest;
import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.exchange.HaltService;
import dev.bullvane.oms.orders.OrderService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.redpanda.RedpandaContainer;

/**
 * Chaos: traders hammer the exchange while the engine service is hard-killed over and over, each time
 * mid-batch with a Kafka transaction open, and a fresh instance takes over from the log and the latest
 * snapshot. Afterwards nothing may be lost, duplicated or different: every ledger invariant holds, no
 * order is stuck, no trade settled twice, and every book equals a clean replay of the whole log.
 */
@SpringBootTest(properties = "bullvane.exchange.mode=kafka")
@AutoConfigureMockMvc
class ChaosTest extends TestSupport {

    static final RedpandaContainer REDPANDA = new RedpandaContainer("redpandadata/redpanda:v26.3.2");
    static final String[] SYMBOLS = {"INFY", "SBIN"};
    static final int TRADERS = 6;
    static final int KILLS = 6;
    /** Snapshots often, so restarts use them; the usual 5% band. */
    static final EngineService.Options OPTIONS = new EngineService.Options(500, 300_000, 150, true);
    static volatile EngineService engine;

    static {
        REDPANDA.start();
        engine = startEngine();
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry r) {
        useDatabase(r, "chaos");
        r.add("bullvane.exchange.kafka-bootstrap", REDPANDA::getBootstrapServers);
    }

    @AfterAll
    static void shutdown() throws InterruptedException {
        engine.close();
        REDPANDA.stop();
    }

    @Autowired
    OrderService orders;
    @Autowired
    HaltService halts;

    @Test
    @Timeout(value = 5, unit = java.util.concurrent.TimeUnit.MINUTES)
    void killingTheEngineRepeatedlyUnderLoadLosesAndDuplicatesNothing() throws Exception {
        List<Trader> traders = new ArrayList<>();
        for (int i = 0; i < TRADERS; i++) {
            Trader t = signup();
            for (String s : SYMBOLS) {
                users.issueShares(t.id(), s, 5_000, "chaos:" + t.id() + ":" + s);
            }
            traders.add(t);
        }
        Map<String, Long> ref = Map.of(
                "INFY", db.sql("SELECT ref_price_ticks FROM symbols WHERE symbol = 'INFY'").query(Long.class).single(),
                "SBIN", db.sql("SELECT ref_price_ticks FROM symbols WHERE symbol = 'SBIN'").query(Long.class).single());

        AtomicBoolean trading = new AtomicBoolean(true);
        AtomicLong placed = new AtomicLong();
        long kills = 0;
        long restoredFromSnapshot = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(TRADERS)) {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < TRADERS; i++) {
                Trader t = traders.get(i);
                long seed = 500 + i;
                done.add(pool.submit(() -> {
                    SplittableRandom rnd = new SplittableRandom(seed);
                    List<Long> mine = new ArrayList<>();
                    while (trading.get()) {
                        String symbol = SYMBOLS[rnd.nextInt(SYMBOLS.length)];
                        try {
                            if (rnd.nextInt(100) < 20 && !mine.isEmpty()) {
                                orders.cancel(t.id(), mine.get(rnd.nextInt(mine.size())));
                            } else if (orders.place(t.id(), UUID.randomUUID().toString(), randomOrder(rnd, symbol, ref.get(symbol))).status() == 201) {
                                mine.add(db.sql("SELECT MAX(id) FROM orders WHERE user_id = ?").param(t.id()).query(Long.class).single());
                                placed.incrementAndGet();
                            }
                        } catch (ApiException e) {
                            // rejected, already filled, or halted: all fine under chaos
                        }
                        // Paced like real clients. Unthrottled threads would starve Redpanda's reactor of
                        // CPU on a laptop, and the test would measure the laptop instead of the exchange.
                        Thread.sleep(5 + rnd.nextInt(15));
                    }
                    return null;
                }));
            }

            try {
                SplittableRandom chaos = new SplittableRandom(99);
                for (int k = 0; k < KILLS; k++) {
                    Thread.sleep(1_500 + chaos.nextInt(1_500));
                    if (k == 2) {
                        halts.halt("INFY");                    // a manual halt and resume in the middle of it all
                    }
                    if (k == 3) {
                        halts.resume("INFY");
                    }
                    engine.kill();                             // mid-batch, transaction open, no goodbye
                    System.out.printf("chaos: kill %d at %d orders%n", k + 1, placed.get());
                    kills++;
                    engine = startEngine();
                    restoredFromSnapshot += engine.status().partitions().stream().filter(p -> p.restoredFromOffset() > 0).count();
                }
            } finally {
                trading.set(false);                    // even if the chaos loop failed: never leave traders running
            }
            for (Future<?> f : done) {
                f.get();
            }
        }
        awaitSettled();

        // Nothing lost, nothing duplicated.
        assertInvariantsHold();
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM orders WHERE status = 'PENDING_NEW'").query(Long.class).single(),
                "every order reached the engine and was settled");
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM (SELECT symbol, trade_id, order_id FROM fills GROUP BY 1, 2, 3 HAVING COUNT(*) > 1) d")
                .query(Long.class).single(), "no trade settled twice");
        long trades = db.sql("SELECT COUNT(*) / 2 FROM fills WHERE symbol IN ('INFY', 'SBIN')").query(Long.class).single();
        assertTrue(trades > 50, "real trading happened: " + trades + " trades");

        // Every book equals a clean replay of the whole log, and agrees with the database.
        for (String s : SYMBOLS) {
            SymbolStatus live = engine.status().symbols().stream().filter(x -> x.symbol().equals(s)).findFirst().orElseThrow();
            assertEquals(replayHash(s, OPTIONS.bandBps(), OPTIONS.bandWindowMillis()), live.stateHash(), s + " book after " + kills + " kills");
            long open = db.sql("SELECT COUNT(*) FROM orders WHERE symbol = ? AND status IN ('NEW', 'PARTIALLY_FILLED')")
                    .param(s).query(Long.class).single();
            assertEquals(open, live.restingOrders(), "resting orders in " + s);
        }
        assertEquals(KILLS, kills);
        assertTrue(restoredFromSnapshot > 0, "restarts used snapshots");
        System.out.printf("chaos: %d kills, %d orders placed, %d trades, %d partition restarts from a snapshot%n",
                kills, placed.get(), trades, restoredFromSnapshot);
    }

    private static EngineService startEngine() {
        EngineService e = new EngineService(REDPANDA.getBootstrapServers(), OPTIONS);
        e.start();
        long deadline = System.currentTimeMillis() + 60_000;
        while (!e.live()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("engine service did not become live: " + e.status());
            }
            Thread.onSpinWait();
        }
        return e;
    }

    private static PlaceOrderRequest randomOrder(SplittableRandom rnd, String symbol, long refTicks) {
        String side = rnd.nextBoolean() ? "BUY" : "SELL";
        long qty = 1 + rnd.nextInt(40);
        if (rnd.nextInt(100) < 10) {
            return new PlaceOrderRequest(symbol, side, "MARKET", "IOC", null, qty);
        }
        long ticks = refTicks + rnd.nextInt(41) - 20;
        String tif = rnd.nextInt(100) < 75 ? "GTC" : "IOC";
        return new PlaceOrderRequest(symbol, side, "LIMIT", tif, BigDecimal.valueOf(ticks * 5, 2), qty);
    }
}
