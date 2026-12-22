package dev.bullvane.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class SnapshotTest {

    /**
     * Runs random commands through one engine. At random points, a second engine is restored from a snapshot
     * of the first; from then on both get the same commands and must emit exactly the same events and keep
     * the same state hash. A restored engine is indistinguishable from the original.
     */
    @ParameterizedTest
    @ValueSource(longs = {11, 22, 33})
    void aRestoredEngineBehavesExactlyLikeTheOriginal(long seed) {
        RandomOrderFlow flow = new RandomOrderFlow(seed, 8);
        RecordingSink a = new RecordingSink();
        RecordingSink b = new RecordingSink();
        MatchingEngine original = new MatchingEngine("TEST", a, 100, 30_000);   // a tight 1% band, so it trips often
        MatchingEngine copy = null;
        java.util.SplittableRandom clock = new java.util.SplittableRandom(seed);
        long time = 0;
        int restores = 0;
        int halts = 0;
        for (long seq = 1; seq <= 60_000; seq++) {
            Command c = seq % 9_000 == 0 ? new Command.Resume() : flow.next();
            time += clock.nextInt(20);
            if (seq % 7_919 == 0) {
                copy = MatchingEngine.restore(original.snapshot(), b);
                restores++;
            }
            a.events.clear();
            b.events.clear();
            original.process(seq, time, c);
            halts += (int) a.events.stream().filter(ev -> ev instanceof Event.Halted).count();
            if (copy != null) {
                copy.process(seq, time, c);
                assertEquals(a.events, b.events, "events at seq " + seq);
                assertEquals(original.stateHash(), copy.stateHash(), "state at seq " + seq);
            }
        }
        assertTrue(restores >= 7);
        assertTrue(halts > 0, "the breaker tripped along the way, so its state was snapshotted too");
        copy.book().checkInvariants();
    }

    @Test
    void aSnapshotThatDoesNotMatchItsHashIsRefused() {
        MatchingEngine e = new MatchingEngine("TEST", EventSink.NOOP);
        e.process(1, Command.NewOrder.limit(1, 1, Side.BUY, 1000, 10));
        e.process(2, Command.NewOrder.limit(2, 1, Side.BUY, 990, 10));
        EngineSnapshot good = e.snapshot();
        long[] bids = good.bids().clone();
        bids[3] = 11;                                      // tamper with a remaining quantity
        EngineSnapshot bad = new EngineSnapshot(good.symbol(), good.lastSeq(), good.processed(), good.lastTradeId(),
                good.bandBps(), good.windowMillis(), good.referencePrice(), good.windowStart(), good.lastTradePrice(),
                good.halted(), bids, good.asks(), good.stateHash());
        assertThrows(IllegalStateException.class, () -> MatchingEngine.restore(bad, EventSink.NOOP));
        assertEquals(e.stateHash(), MatchingEngine.restore(good, EventSink.NOOP).stateHash());
    }

    @Test
    void aRestoredEngineStillIgnoresCommandsItHasAlreadySeen() {
        MatchingEngine e = new MatchingEngine("TEST", EventSink.NOOP);
        e.process(5, Command.NewOrder.limit(1, 1, Side.BUY, 1000, 10));
        MatchingEngine r = MatchingEngine.restore(e.snapshot(), EventSink.NOOP);
        assertEquals(false, r.process(5, Command.NewOrder.limit(1, 1, Side.BUY, 1000, 10)));
        assertEquals(1, r.book().orderCount());
    }
}
