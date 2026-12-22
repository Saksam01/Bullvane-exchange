package dev.bullvane.engineservice;

import dev.bullvane.engine.OrderBook;
import dev.bullvane.engine.Side;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Level;
import java.util.ArrayList;
import java.util.List;

/**
 * Remembers the top levels of one book as last published, and after each command reports exactly
 * which levels changed. A level that falls out of the top {@value EventsMessage#DEPTH} is reported
 * as quantity 0, so a subscriber's view is always the engine's top levels, never a stale level.
 */
final class DepthTracker {

    private static final int N = EventsMessage.DEPTH;

    private final long[][] prices = {new long[N], new long[N]};       // [BUY, SELL]
    private final long[][] qtys = {new long[N], new long[N]};
    private final int[] counts = new int[2];
    private final long[] nextPrices = new long[N];
    private final long[] nextQtys = new long[N];

    /** Takes the book as already published, without reporting anything (used after a rebuild). */
    void reset(OrderBook book) {
        for (Side side : Side.values()) {
            int s = side.ordinal();
            counts[s] = book.depth(side, prices[s], qtys[s]);
        }
    }

    /** Changes since the last call, and remembers the new state. */
    List<Level> diff(OrderBook book) {
        List<Level> changes = new ArrayList<>(4);
        for (Side side : Side.values()) {
            int s = side.ordinal();
            int n = book.depth(side, nextPrices, nextQtys);
            long[] oldP = prices[s];
            long[] oldQ = qtys[s];
            int oldN = counts[s];
            for (int i = 0; i < oldN; i++) {                      // levels that disappeared
                if (indexOf(nextPrices, n, oldP[i]) < 0) {
                    changes.add(new Level(side, oldP[i], 0));
                }
            }
            for (int i = 0; i < n; i++) {                         // levels that are new or changed size
                int j = indexOf(oldP, oldN, nextPrices[i]);
                if (j < 0 || oldQ[j] != nextQtys[i]) {
                    changes.add(new Level(side, nextPrices[i], nextQtys[i]));
                }
            }
            System.arraycopy(nextPrices, 0, oldP, 0, n);
            System.arraycopy(nextQtys, 0, oldQ, 0, n);
            counts[s] = n;
        }
        return changes;
    }

    private static int indexOf(long[] a, int n, long v) {
        for (int i = 0; i < n; i++) {
            if (a[i] == v) {
                return i;
            }
        }
        return -1;
    }
}
