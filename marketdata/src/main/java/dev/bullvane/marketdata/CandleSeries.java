package dev.bullvane.marketdata;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** OHLCV candles of one interval for one symbol, built from trades. Keeps the most recent {@code capacity}. */
final class CandleSeries {

    /** Times are epoch milliseconds of the candle's start. Prices in ticks. */
    record Candle(long time, long open, long high, long low, long close, long volume) {
    }

    private final long intervalMs;
    private final int capacity;
    private final ArrayDeque<Candle> candles = new ArrayDeque<>();

    CandleSeries(long intervalMs, int capacity) {
        this.intervalMs = intervalMs;
        this.capacity = capacity;
    }

    /** Adds a trade and returns the candle it updated. Trades older than the current candle go into the current one. */
    Candle onTrade(long timeMs, long price, long qty) {
        long bucket = timeMs - Math.floorMod(timeMs, intervalMs);
        Candle last = candles.peekLast();
        Candle updated;
        if (last == null || bucket > last.time()) {
            updated = new Candle(bucket, price, price, price, price, qty);
            candles.addLast(updated);
            if (candles.size() > capacity) {
                candles.removeFirst();
            }
        } else {
            updated = new Candle(last.time(), last.open(), Math.max(last.high(), price), Math.min(last.low(), price), price,
                    last.volume() + qty);
            candles.removeLast();
            candles.addLast(updated);
        }
        return updated;
    }

    List<Candle> all() {
        return new ArrayList<>(candles);
    }

    long intervalMs() {
        return intervalMs;
    }
}
