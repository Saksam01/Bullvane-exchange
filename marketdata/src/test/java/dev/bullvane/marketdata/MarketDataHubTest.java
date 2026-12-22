package dev.bullvane.marketdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engine.HaltReason;
import dev.bullvane.engine.Side;
import dev.bullvane.protocol.EngineEvent;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Level;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The hub without Kafka: the test thread plays the hub thread, and clients are fake sockets that can be
 * made fast, frozen or stuck. Each fake client rebuilds the book exactly as a browser would, and must
 * never see a sequence gap.
 */
class MarketDataHubTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    final MarketDataHub hub = new MarketDataHub(new MdProperties("unused:0", 200, 2_000), JSON, metrics);
    final TreeMap<Long, Long> engineBids = new TreeMap<>(Comparator.reverseOrder());
    final TreeMap<Long, Long> engineAsks = new TreeMap<>();
    final SplittableRandom rnd = new SplittableRandom(7);
    long seq;

    @Test
    void aFastClientRebuildsTheExactBookFromSnapshotPlusDeltas() throws Exception {
        FakeClient c = connect(new FakeClient());
        subscribe(c, "book.ABC", "trades.ABC");
        pump(3_000);
        settle(c);

        assertEquals(0, c.gaps, "no sequence gaps");
        assertEquals(engineBids, c.bids);
        assertEquals(engineAsks, c.asks);
        assertTrue(c.trades > 0);
    }

    @Test
    void haltsAndResumesReachTickerSubscribersAndTheSnapshot() throws Exception {
        FakeClient c = connect(new FakeClient());
        subscribe(c, "tickers");
        pump(50);
        hub.onEvents(new EventsMessage("ABC", ++seq, List.of(new EngineEvent.Halted(HaltReason.PRICE_BAND, 1_000, 1_060)), List.of()), 0);
        settle(c);
        JsonNode halted = lastTicker(c);
        assertEquals("HALTED", halted.get("status").asString());
        assertEquals("PRICE_BAND", halted.get("haltReason").asString());

        FakeClient late = connect(new FakeClient());
        subscribe(late, "tickers");
        settle(late);
        JsonNode snap = JSON.readTree(late.raw.stream().filter(t -> t.contains("tickers.snapshot")).findFirst().orElseThrow());
        assertEquals("HALTED", snap.get("tickers").get(0).get("status").asString(), "a late joiner sees the halt too");

        hub.onEvents(new EventsMessage("ABC", ++seq, List.of(new EngineEvent.Resumed(1_000)), List.of()), 0);
        settle(c);
        assertEquals("TRADING", lastTicker(c).get("status").asString());
        assertTrue(lastTicker(c).get("haltReason").isNull());
    }

    static JsonNode lastTicker(FakeClient c) {
        for (int i = c.raw.size() - 1; i >= 0; i--) {
            JsonNode m = JSON.readTree(c.raw.get(i));
            if ("ticker".equals(m.get("type").asString())) {
                return m;
            }
        }
        throw new AssertionError("no ticker received");
    }

    @Test
    void aClientThatJoinsLateGetsTheCurrentBookNotTheHistory() throws Exception {
        pump(500);
        FakeClient late = connect(new FakeClient());
        subscribe(late, "book.ABC");
        pump(100);
        settle(late);

        assertTrue(late.snapshots >= 1);
        assertEquals(0, late.gaps);
        assertEquals(engineBids, late.bids);
        assertEquals(engineAsks, late.asks);
    }

    @Test
    void aSlowClientIsConflatedThenResnapshottedAndNeverSeesAGap() throws Exception {
        FakeClient fast = connect(new FakeClient());
        FakeClient slow = connect(new FakeClient());
        subscribe(fast, "book.ABC");
        subscribe(slow, "book.ABC");
        slow.awaitQuiet();
        slow.freeze();

        for (int i = 0; i < 1_000; i++) {                   // far more than max-backlog (200), with no housekeeping
            hub.onEvents(randomEvents(), i);
        }
        assertTrue(metrics.counter("md.conflations").count() >= 1, "the slow client was switched to conflation");

        slow.thaw();
        settle(slow, fast);                                 // caught up: gets a fresh snapshot
        pump(100);
        settle(slow, fast);

        assertEquals(0, slow.gaps, "skipped updates arrive as a snapshot, never as a gap");
        assertTrue(slow.snapshots >= 2);
        assertTrue(slow.received < fast.received, "the slow client was sent less, not everything late");
        assertEquals(engineBids, slow.bids);
        assertEquals(engineAsks, slow.asks);
        assertEquals(engineBids, fast.bids);
        assertEquals(0, fast.gaps);
    }

    @Test
    void aClientStuckBeyondTheTimeoutIsDisconnected() throws Exception {
        FakeClient stuck = connect(new FakeClient());
        subscribe(stuck, "book.ABC");
        stuck.awaitQuiet();
        stuck.freeze();
        for (int i = 0; i < 1_000; i++) {
            hub.onEvents(randomEvents(), i);
        }
        hub.housekeeping(System.currentTimeMillis());       // still stuck mid-send: not treated as caught up
        assertEquals(0, stuck.closeCode);
        hub.housekeeping(System.currentTimeMillis() + 2_001);

        assertEquals(1013, stuck.closeCode);
        assertEquals(1.0, metrics.counter("md.disconnects.slow").count());
        stuck.thaw();
    }

    @Test
    void channelNamesAreValidated() {
        assertTrue(MarketDataHub.valid("book.INFY"));
        assertTrue(MarketDataHub.valid("candles.INFY.1m"));
        assertTrue(MarketDataHub.valid("tickers"));
        assertFalse(MarketDataHub.valid("book.infy"));
        assertFalse(MarketDataHub.valid("candles.INFY.7m"));
        assertFalse(MarketDataHub.valid("orders.INFY"));
        assertFalse(MarketDataHub.valid(null));
    }

    // ---------------------------------------------------------------- helpers

    /** Like the real hub loop: apply events, with housekeeping in between. */
    void pump(int n) {
        for (int i = 0; i < n; i++) {
            hub.onEvents(randomEvents(), i);
            if (i % 20 == 0) {
                hub.housekeeping(System.currentTimeMillis());
            }
        }
    }

    /** Runs housekeeping until every client has caught up and left conflation. */
    void settle(FakeClient... clients) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            hub.housekeeping(System.currentTimeMillis());
            boolean done = true;
            for (FakeClient c : clients) {
                done &= c.session.idle() && !c.session.conflating;
            }
            if (done) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("clients did not catch up");
    }

    FakeClient connect(FakeClient c) {
        ClientSession s = new ClientSession(c);
        c.session = s;
        hub.connect(s);
        hub.runRequests();
        s.start();
        return c;
    }

    void subscribe(FakeClient c, String... channels) {
        for (String ch : channels) {
            hub.subscribe(c.session, ch);
        }
        hub.runRequests();
    }

    /** A random command's worth of book changes and maybe a trade, applied to the test's own copy of the book. */
    EventsMessage randomEvents() {
        List<Level> changes = new ArrayList<>();
        int n = 1 + rnd.nextInt(3);
        for (int i = 0; i < n; i++) {
            Side side = rnd.nextBoolean() ? Side.BUY : Side.SELL;
            long price = side == Side.BUY ? 990 + rnd.nextInt(10) : 1_001 + rnd.nextInt(10);
            long qty = rnd.nextInt(4) == 0 ? 0 : 1 + rnd.nextInt(500);
            TreeMap<Long, Long> book = side == Side.BUY ? engineBids : engineAsks;
            if (qty == 0) {
                book.remove(price);
            } else {
                book.put(price, qty);
            }
            changes.add(new Level(side, price, qty));
        }
        List<EngineEvent> events = rnd.nextInt(3) == 0
                ? List.of(new EngineEvent.Trade(++seq, 1_000, 5, 1, 1, 2, 2, Side.BUY))
                : List.of();
        return new EventsMessage("ABC", ++seq, events, changes);
    }

    /** A fake browser: rebuilds the book from what it receives, counting gaps. Can be frozen to simulate a slow link. */
    static final class FakeClient implements ClientSession.Outbound {
        private static int ids;
        final String id = "c" + (++ids);
        final TreeMap<Long, Long> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, Long> asks = new TreeMap<>();
        final List<String> raw = new CopyOnWriteArrayList<>();
        final Semaphore gate = new Semaphore(1);
        ClientSession session;
        volatile int received;
        volatile int snapshots;
        volatile int gaps;
        volatile int trades;
        volatile int closeCode;
        long lastSeq = -1;

        void freeze() throws InterruptedException {
            gate.acquire();
        }

        void thaw() {
            gate.release();
        }

        void awaitQuiet() throws InterruptedException {
            long deadline = System.currentTimeMillis() + 10_000;
            while (!session.idle() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public void send(String text) throws IOException {
            try {
                gate.acquire();
                gate.release();
            } catch (InterruptedException e) {
                throw new IOException("interrupted");
            }
            received++;
            raw.add(text);
            JsonNode m = JSON.readTree(text);
            switch (m.get("type").asString()) {
                case "book.snapshot" -> {
                    snapshots++;
                    bids.clear();
                    asks.clear();
                    m.get("bids").forEach(l -> bids.put(ticks(l.get(0)), l.get(1).asLong()));
                    m.get("asks").forEach(l -> asks.put(ticks(l.get(0)), l.get(1).asLong()));
                    lastSeq = m.get("seq").asLong();
                }
                case "book.delta" -> {
                    long s = m.get("seq").asLong();
                    if (s != lastSeq + 1) {
                        gaps++;
                    }
                    lastSeq = s;
                    for (JsonNode c : m.get("changes")) {
                        TreeMap<Long, Long> side = c.get(0).asString().equals("B") ? bids : asks;
                        long qty = c.get(2).asLong();
                        if (qty == 0) {
                            side.remove(ticks(c.get(1)));
                        } else {
                            side.put(ticks(c.get(1)), qty);
                        }
                    }
                }
                case "trade" -> trades++;
                default -> {
                }
            }
        }

        private static long ticks(JsonNode price) {
            return new java.math.BigDecimal(price.asString()).movePointRight(2).longValueExact() / 5;
        }

        @Override
        public void close(int code, String reason) {
            closeCode = code;
        }

        @Override
        public boolean isOpen() {
            return closeCode == 0;
        }
    }

}
