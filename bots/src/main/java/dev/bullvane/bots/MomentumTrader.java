package dev.bullvane.bots;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Follows short-term trends: samples each symbol's price every step, and when the latest price is clearly
 * above (below) its recent average, buys (sells) with an immediate-or-cancel order through the spread.
 * Keeps its position within limits.
 */
public final class MomentumTrader implements Bot {

    static final int WINDOW = 20;
    static final double THRESHOLD = 0.0015;
    static final long MAX_POSITION = 3_000;

    private final String name;
    private final long startingShares;
    private final Map<String, ArrayDeque<Long>> history = new HashMap<>();
    private final Map<String, Long> shares = new HashMap<>();
    private int steps;

    public MomentumTrader(String name, long startingShares) {
        this.name = name;
        this.startingShares = startingShares;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String kind() {
        return "momentum";
    }

    @Override
    public long pauseMs() {
        return 1_500;
    }

    @Override
    public void step(Exchange ex, Market m, SplittableRandom rnd) {
        List<String> symbols = m.symbols();
        if (steps++ % 10 == 0) {
            ex.balances().forEach((asset, h) -> shares.put(asset, h.total()));
        }
        String best = null;
        double strongest = 0;
        for (String s : symbols) {
            if (m.halted(s)) {
                history.remove(s);                     // a halt breaks the trend: start the window again
                continue;
            }
            long price = m.mid(s);
            ArrayDeque<Long> h = history.computeIfAbsent(s, k -> new ArrayDeque<>());
            h.addLast(price);
            if (h.size() > WINDOW) {
                h.removeFirst();
            }
            double signal = signal(h);
            if (Math.abs(signal) > Math.abs(strongest)) {
                strongest = signal;
                best = s;
            }
        }
        if (best == null || Math.abs(strongest) < THRESHOLD) {
            return;
        }
        long position = shares.getOrDefault(best, startingShares) - startingShares;
        long qty = 20 + rnd.nextInt(60);
        if (strongest > 0 && position + qty <= MAX_POSITION) {
            long ask = m.bestAsk(best) > 0 ? m.bestAsk(best) : m.mid(best);
            ex.place(new Exchange.Order(best, "BUY", "LIMIT", "IOC", ask + 2, qty));
            shares.put(best, shares.getOrDefault(best, startingShares) + qty);   // until the next balance refresh
        } else if (strongest < 0 && position - qty >= -MAX_POSITION) {
            long bid = m.bestBid(best) > 0 ? m.bestBid(best) : m.mid(best);
            ex.place(new Exchange.Order(best, "SELL", "LIMIT", "IOC", Math.max(1, bid - 2), qty));
            shares.put(best, shares.getOrDefault(best, startingShares) - qty);
        }
    }

    /** Latest price relative to the window's average, minus one: +0.002 means 0.2% above trend. */
    static double signal(ArrayDeque<Long> h) {
        if (h.size() < WINDOW / 2) {
            return 0;
        }
        double avg = h.stream().mapToLong(Long::longValue).average().orElse(0);
        return avg == 0 ? 0 : h.peekLast() / avg - 1;
    }
}
