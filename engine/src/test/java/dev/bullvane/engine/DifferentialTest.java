package dev.bullvane.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Feeds the same random command stream to the real engine and to {@link ReferenceMatcher} and
 * requires every single event to be identical: same trades, same prices, same quantities, same
 * order, same cancels and rejects.
 *
 * <p>Default: 100,000 commands in total across three seeds. {@code mvn test -Pdeep} runs 1,000,000.
 */
class DifferentialTest {

    static final int TOTAL = Integer.getInteger("bullvane.diff.orders", 100_000);
    static final int SEEDS = 3;

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {7, 42, 2026})
    void fastEngineMatchesTheReferenceEventForEvent(long seed) {
        RecordingSink fastEvents = new RecordingSink();
        RecordingSink refEvents = new RecordingSink();
        MatchingEngine engine = new MatchingEngine("TEST", fastEvents);
        ReferenceMatcher reference = new ReferenceMatcher();
        RandomOrderFlow flow = new RandomOrderFlow(seed, 6);

        Map<Class<?>, Integer> seen = new java.util.HashMap<>();
        Map<CancelReason, Integer> cancels = new EnumMap<>(CancelReason.class);
        int commands = TOTAL / SEEDS;
        int maxBook = 0;

        for (long seq = 1; seq <= commands; seq++) {
            Command cmd = flow.next();
            engine.process(seq, cmd);
            reference.process(seq, cmd, refEvents);

            List<Event> fast = fastEvents.drain();
            List<Event> ref = refEvents.drain();
            if (!fast.equals(ref)) {
                fail("seed " + seed + ", command #" + seq + " " + cmd + "\n  engine:    " + fast + "\n  reference: " + ref);
            }
            for (Event e : fast) {
                seen.merge(e.getClass(), 1, Integer::sum);
                if (e instanceof Event.Cancelled c) {
                    cancels.merge(c.reason(), 1, Integer::sum);
                }
            }
            maxBook = Math.max(maxBook, engine.book().orderCount());

            if (seq % 5_000 == 0) {
                assertSameBook(engine, reference, seq);
            }
        }
        assertSameBook(engine, reference, commands);

        // The stream must actually exercise the interesting paths, or the comparison proves little.
        assertTrue(seen.getOrDefault(Event.Trade.class, 0) > commands / 10, "plenty of trades");
        assertTrue(seen.getOrDefault(Event.Rejected.class, 0) > 0, "some rejects");
        assertTrue(seen.getOrDefault(Event.CancelRejected.class, 0) > 0, "some cancel rejects");
        for (CancelReason reason : CancelReason.values()) {
            if (reason == CancelReason.CIRCUIT_BREAKER) {
                continue;                                  // no price band here: CircuitBreakerTest covers it
            }
            assertTrue(cancels.getOrDefault(reason, 0) > 0, "some cancels for " + reason);
        }
        System.out.printf("seed %d: %,d commands, %,d trades, %s, max book %,d orders%n",
                seed, commands, seen.get(Event.Trade.class), cancels, maxBook);
    }

    private static void assertSameBook(MatchingEngine engine, ReferenceMatcher reference, long seq) {
        OrderBook book = engine.book();
        book.checkInvariants();
        assertEquals(reference.orderCount(), book.orderCount(), "order count at " + seq);
        assertEquals(reference.bestBid(), book.bestBid(), "best bid at " + seq);
        assertEquals(reference.bestAsk(), book.bestAsk(), "best ask at " + seq);
        for (long id : reference.liveIds()) {
            assertEquals(reference.remaining(id), book.remaining(id), "remaining of order " + id + " at " + seq);
        }
    }
}
