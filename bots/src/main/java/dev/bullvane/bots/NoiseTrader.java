package dev.bullvane.bots;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Random flow: small market orders, limit orders on both sides of the mid (some crossing, some resting),
 * and cancels of its own old orders. It remembers the resting orders it placed and never keeps more than
 * {@value #MAX_OPEN_PER_SYMBOL} per symbol: placing one more cancels the oldest. Cancelling one that has
 * filled in the meantime is simply refused by the exchange.
 */
public final class NoiseTrader implements Bot {

    static final int MAX_OPEN_PER_SYMBOL = 12;

    private final String name;
    private final Map<String, ArrayDeque<Long>> resting = new HashMap<>();

    public NoiseTrader(String name) {
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String kind() {
        return "noise";
    }

    @Override
    public long pauseMs() {
        return 900;
    }

    @Override
    public void step(Exchange ex, Market m, SplittableRandom rnd) {
        for (String h : m.symbols()) {
            ArrayDeque<Long> mine = resting.get(h);
            if (m.halted(h) && mine != null && !mine.isEmpty()) {
                mine.forEach(ex::cancel);              // out of a halted symbol: no stale orders when it reopens
                mine.clear();
            }
        }
        List<String> symbols = m.tradable();
        if (symbols.isEmpty()) {
            return;
        }
        String sym = symbols.get(rnd.nextInt(symbols.size()));
        String side = rnd.nextBoolean() ? "BUY" : "SELL";
        int roll = rnd.nextInt(100);
        if (roll < 20) {
            ex.place(new Exchange.Order(sym, side, "MARKET", "IOC", 0, 1 + rnd.nextInt(20)));
        } else if (roll < 75) {
            long mid = m.mid(sym);
            // Mostly a few ticks passive; sometimes through the spread.
            long offset = rnd.nextInt(7) - 2;
            long price = "BUY".equals(side) ? mid - offset : mid + offset;
            boolean gtc = rnd.nextInt(10) < 6;
            Exchange.Placed p = ex.place(new Exchange.Order(sym, side, "LIMIT", gtc ? "GTC" : "IOC", Math.max(1, price), 1 + rnd.nextInt(40)));
            if (gtc && p.accepted()) {
                ArrayDeque<Long> mine = resting.computeIfAbsent(sym, k -> new ArrayDeque<>());
                mine.addLast(p.orderId());
                while (mine.size() > MAX_OPEN_PER_SYMBOL) {
                    ex.cancel(mine.pollFirst());
                }
            }
        } else {
            ArrayDeque<Long> mine = resting.getOrDefault(sym, new ArrayDeque<>());
            for (int i = 1 + rnd.nextInt(2); i > 0 && !mine.isEmpty(); i--) {
                ex.cancel(mine.pollFirst());                            // oldest first
            }
        }
    }
}
