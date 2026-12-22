package dev.bullvane.engineservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engine.Command;
import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.MatchingEngine;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Level;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A subscriber that starts from an empty book and applies every published change, in order, must
 * always hold exactly the engine's top levels: after every single command, over a long random session.
 */
class DepthTrackerTest {

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3})
    void appliedChangesAlwaysReproduceTheEnginesVisibleDepth(long seed) {
        MatchingEngine engine = new MatchingEngine("T", EventSink.NOOP);
        DepthTracker tracker = new DepthTracker();
        Map<Side, TreeMap<Long, Long>> view = Map.of(
                Side.BUY, new TreeMap<>(Comparator.reverseOrder()), Side.SELL, new TreeMap<>());
        SplittableRandom rnd = new SplittableRandom(seed);
        List<Long> live = new ArrayList<>();
        long changes = 0;

        for (long seq = 1; seq <= 50_000; seq++) {
            Command cmd;
            if (rnd.nextInt(100) < 30 && !live.isEmpty()) {
                long id = live.remove(rnd.nextInt(live.size()));
                cmd = new Command.CancelOrder(id, id % 7);
            } else {
                Side side = rnd.nextBoolean() ? Side.BUY : Side.SELL;
                long price = 1_000 + rnd.nextInt(80) - 40 + (side == Side.BUY ? -3 : 3);
                TimeInForce tif = rnd.nextInt(10) < 8 ? TimeInForce.GTC : TimeInForce.IOC;
                cmd = new Command.NewOrder(seq, seq % 7, side, OrderType.LIMIT, tif, price, 1 + rnd.nextInt(50));
                live.add(seq);
            }
            engine.process(seq, cmd);
            for (Level l : tracker.diff(engine.book())) {
                if (l.qty() == 0) {
                    view.get(l.side()).remove(l.price());
                } else {
                    view.get(l.side()).put(l.price(), l.qty());
                }
                changes++;
            }
            for (Side side : Side.values()) {
                long[] p = new long[EventsMessage.DEPTH];
                long[] q = new long[EventsMessage.DEPTH];
                int n = engine.book().depth(side, p, q);
                TreeMap<Long, Long> v = view.get(side);
                assertEquals(n, v.size(), "level count, " + side + " after seq " + seq);
                int i = 0;
                for (Map.Entry<Long, Long> e : v.entrySet()) {
                    assertEquals(p[i], e.getKey(), "price at level " + i);
                    assertEquals(q[i], e.getValue(), "qty at level " + i);
                    i++;
                }
            }
        }
        assertTrue(changes > 50_000, "the book actually moved: " + changes + " level changes");
    }
}
