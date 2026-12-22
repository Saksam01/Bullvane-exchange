package dev.bullvane.engine;

/**
 * Halts trading in a symbol when its price moves too far too fast.
 *
 * <p>A trade may only print within {@code bandBps} of the <b>reference price</b>. The first trade sets the
 * reference; after that it rolls forward to the latest trade price once every {@code windowMillis} of
 * command time. A trade that would print outside the band does not happen: the symbol halts instead. While
 * halted, new orders are rejected (cancels still work) until a {@link Command.Resume} arrives.
 *
 * <p>Time comes from the commands (their timestamps are part of the log), never from a clock, so a replay
 * of the log trips and resets the breaker at exactly the same points. A band of 0 disables the price check;
 * manual halts still work.
 */
final class CircuitBreaker {

    final int bandBps;
    final long windowMillis;
    long reference;          // 0 until the first trade
    long windowStart;
    long lastTradePrice;     // 0 until the first trade
    boolean halted;

    CircuitBreaker(int bandBps, long windowMillis) {
        if (bandBps < 0 || windowMillis <= 0) {
            throw new IllegalArgumentException("band " + bandBps + " bps, window " + windowMillis + " ms");
        }
        this.bandBps = bandBps;
        this.windowMillis = windowMillis;
    }

    static CircuitBreaker disabled() {
        return new CircuitBreaker(0, Long.MAX_VALUE);
    }

    /** Called before each command with that command's time ({@code < 0}: no time, nothing rolls). */
    void roll(long time) {
        if (time < 0) {
            return;
        }
        if (reference == 0) {
            windowStart = time;
        } else if (time - windowStart >= windowMillis) {
            reference = lastTradePrice;
            windowStart = time;
        }
    }

    /** True if a trade may print at this price. */
    boolean allows(long price) {
        return bandBps == 0 || reference == 0
                || Math.abs(price - reference) * 10_000L <= (long) bandBps * reference;
    }

    void traded(long price) {
        lastTradePrice = price;
        if (reference == 0) {
            reference = price;
        }
    }

    void resume(long time) {
        halted = false;
        reference = lastTradePrice;      // the last price that was inside the band
        if (time >= 0) {
            windowStart = time;
        }
    }

    long hash(long h) {
        h = Hashing.mix(h, bandBps);
        h = Hashing.mix(h, reference);
        h = Hashing.mix(h, windowStart);
        h = Hashing.mix(h, lastTradePrice);
        return Hashing.mix(h, halted ? 1 : 0);
    }
}
