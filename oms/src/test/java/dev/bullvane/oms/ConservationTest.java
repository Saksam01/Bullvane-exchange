package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.oms.api.Dtos.PlaceOrderRequest;
import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.exchange.OutboxRelay;
import dev.bullvane.oms.orders.OrderService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Many traders hammer two symbols at once with random limit, market, IOC and FOK orders and
 * cancels, while the engines match and settle concurrently. Afterwards no rupee and no share
 * may have appeared or vanished, and the engines' books must agree with the database.
 */
class ConservationTest extends IntegrationTest {

    static final String[] SYMBOLS = {"WIPRO", "ITC"};
    static final int TRADERS = 12;
    static final int ORDERS_EACH = 120;

    @Autowired
    OrderService orders;
    @Autowired
    OutboxRelay relay;

    @Test
    void concurrentRandomTradingConservesEverything() throws Exception {
        List<Trader> traders = new ArrayList<>();
        for (int i = 0; i < TRADERS; i++) {
            Trader t = signup();
            for (String s : SYMBOLS) {
                users.issueShares(t.id(), s, 2_000, "conservation:" + t.id() + ":" + s);
            }
            traders.add(t);
        }
        AtomicLong placed = new AtomicLong();
        AtomicLong rejected = new AtomicLong();
        AtomicLong cancels = new AtomicLong();
        ConcurrentHashMap<String, Long> refTicks = new ConcurrentHashMap<>();
        for (String s : SYMBOLS) {
            refTicks.put(s, db.sql("SELECT ref_price_ticks FROM symbols WHERE symbol = ?").param(s).query(Long.class).single());
        }

        long t0 = System.nanoTime();
        try (ExecutorService pool = Executors.newFixedThreadPool(TRADERS)) {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < TRADERS; i++) {
                Trader t = traders.get(i);
                long seed = 1000 + i;
                done.add(pool.submit(() -> {
                    SplittableRandom rnd = new SplittableRandom(seed);
                    List<Long> mine = new ArrayList<>();
                    for (int n = 0; n < ORDERS_EACH; n++) {
                        String symbol = SYMBOLS[rnd.nextInt(SYMBOLS.length)];
                        if (rnd.nextInt(100) < 20 && !mine.isEmpty()) {
                            try {
                                orders.cancel(t.id(), mine.get(rnd.nextInt(mine.size())));
                                cancels.incrementAndGet();
                            } catch (ApiException e) {
                                // already filled or cancelled: fine
                            }
                            continue;
                        }
                        try {
                            long id = orders.place(t.id(), UUID.randomUUID().toString(), randomOrder(rnd, symbol, refTicks.get(symbol))).status() == 201
                                    ? lastOrderId(t.id()) : -1;
                            if (id > 0) {
                                mine.add(id);
                                placed.incrementAndGet();
                            } else {
                                rejected.incrementAndGet();
                            }
                        } catch (ApiException e) {
                            rejected.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : done) {
                f.get();
            }
        }
        long t1 = System.nanoTime();
        awaitSettled();
        long t2 = System.nanoTime();

        assertInvariantsHold();
        long trades = db.sql("SELECT COUNT(*) / 2 FROM fills WHERE symbol IN ('WIPRO', 'ITC')").query(Long.class).single();
        assertTrue(trades > 100, "expected real matching activity, got " + trades + " trades");

        // The in-memory books agree with the database's view of open orders.
        for (OutboxRelay.EngineStatus e : relay.status()) {
            long open = db.sql("SELECT COUNT(*) FROM orders WHERE symbol = ? AND status IN ('NEW', 'PARTIALLY_FILLED')")
                    .param(e.symbol()).query(Long.class).single();
            assertEquals(open, e.restingOrders(), "resting orders in engine-" + e.symbol());
        }
        System.out.printf("conservation: %d orders placed, %d rejected, %d cancels, %d trades; placing took %d ms, settling caught up %d ms later%n",
                placed.get(), rejected.get(), cancels.get(), trades, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000);
    }

    private long lastOrderId(long userId) {
        return db.sql("SELECT MAX(id) FROM orders WHERE user_id = ?").param(userId).query(Long.class).single();
    }

    private static PlaceOrderRequest randomOrder(SplittableRandom rnd, String symbol, long refTicks) {
        String side = rnd.nextBoolean() ? "BUY" : "SELL";
        long qty = 1 + rnd.nextInt(60);
        int kind = rnd.nextInt(100);
        if (kind < 10) {
            return new PlaceOrderRequest(symbol, side, "MARKET", rnd.nextBoolean() ? "IOC" : "FOK", null, qty);
        }
        long ticks = refTicks + rnd.nextInt(41) - 20;                 // within +/- Rs 1.00 of the reference
        String tif = kind < 75 ? "GTC" : kind < 90 ? "IOC" : "FOK";
        return new PlaceOrderRequest(symbol, side, "LIMIT", tif, BigDecimal.valueOf(ticks * 5, 2), qty);
    }
}
