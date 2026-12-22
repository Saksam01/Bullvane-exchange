package dev.bullvane.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The properties crash recovery depends on: the engine is a pure function of its input log,
 * and replaying commands it has already applied changes nothing.
 */
class ReplayTest {

    static final int COMMANDS = 50_000;

    static List<Command> log(long seed) {
        RandomOrderFlow flow = new RandomOrderFlow(seed, 6);
        List<Command> log = new ArrayList<>(COMMANDS);
        for (int i = 0; i < COMMANDS; i++) {
            log.add(flow.next());
        }
        return log;
    }

    @Test
    void sameLogGivesTheSameEventsAndTheSameBook() {
        List<Command> log = log(99);
        RecordingSink first = new RecordingSink();
        RecordingSink second = new RecordingSink();
        MatchingEngine a = new MatchingEngine("INFY", first);
        MatchingEngine b = new MatchingEngine("INFY", second);

        for (int i = 0; i < log.size(); i++) {
            a.process(i + 1, log.get(i));
            b.process(i + 1, log.get(i));
        }

        assertEquals(first.events, second.events);
        assertEquals(a.stateHash(), b.stateHash());
    }

    @Test
    void replayingAlreadyAppliedCommandsIsHarmless() {
        List<Command> log = log(7);
        RecordingSink once = new RecordingSink();
        RecordingSink replayed = new RecordingSink();
        MatchingEngine clean = new MatchingEngine("INFY", once);
        MatchingEngine crashy = new MatchingEngine("INFY", replayed);

        for (int i = 0; i < log.size(); i++) {
            clean.process(i + 1, log.get(i));
        }
        // The second engine "crashes" twice and is handed overlapping chunks of the log again,
        // like a consumer that rewinds to an older committed offset.
        feed(crashy, log, 0, 20_000);
        feed(crashy, log, 12_000, 35_000);
        feed(crashy, log, 30_000, COMMANDS);

        assertEquals(once.events, replayed.events, "no event emitted twice");
        assertEquals(clean.stateHash(), crashy.stateHash());
        assertEquals(8_000 + 5_000, crashy.duplicatesIgnored());
    }

    @Test
    void theStateHashNoticesAnyDifference() {
        List<Command> log = log(3);
        MatchingEngine a = new MatchingEngine("INFY", EventSink.NOOP);
        int skip = -1;
        for (int i = 0; i < log.size(); i++) {
            long tradesBefore = a.book().lastTradeId();
            a.process(i + 1, log.get(i));
            if (skip < 0 && i >= 25_000 && a.book().lastTradeId() > tradesBefore) {
                skip = i;                  // the first command after 25,000 that traded
            }
        }
        MatchingEngine b = new MatchingEngine("INFY", EventSink.NOOP);
        for (int i = 0; i < log.size(); i++) {
            if (i != skip) {               // b misses exactly that one command
                b.process(i + 1, log.get(i));
            }
        }
        assertNotEquals(-1, skip);
        assertNotEquals(a.stateHash(), b.stateHash());
    }

    private static void feed(MatchingEngine engine, List<Command> log, int from, int to) {
        for (int i = from; i < to; i++) {
            engine.process(i + 1, log.get(i));
        }
    }
}
