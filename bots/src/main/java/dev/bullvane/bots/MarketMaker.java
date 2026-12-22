package dev.bullvane.bots;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Keeps a two-sided ladder of quotes around fair value, one symbol per step in rotation: cancels its old
 * quotes, then posts {@value #LEVELS} bids and {@value #LEVELS} asks. It leans against its inventory: holding
 * more shares than it started with moves both quotes down (sell more readily, buy less), and the reverse.
 */
public final class MarketMaker implements Bot {

    static final int LEVELS = 3;
    static final int MAX_SKEW_TICKS = 4;

    private final String name;
    private final long startingShares;
    private final Map<String, Long> shares = new HashMap<>();
    private int next;
    private int steps;

    public MarketMaker(String name, long startingShares) {
        this.name = name;
        this.startingShares = startingShares;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String kind() {
        return "market-maker";
    }

    @Override
    public long pauseMs() {
        return 1_200;
    }

    /** Halted symbols whose quotes this maker has already pulled. */
    private final java.util.Set<String> pulled = new java.util.HashSet<>();

    @Override
    public void step(Exchange ex, Market m, SplittableRandom rnd) {
        List<String> symbols = m.symbols();
        if (symbols.isEmpty()) {
            return;
        }
        if (steps++ % 20 == 0) {
            ex.balances().forEach((asset, h) -> shares.put(asset, h.total()));
        }
        String sym = symbols.get(next++ % symbols.size());
        if (m.halted(sym)) {
            // Pull the quotes, once per halt, as real market makers do. Left in the book, quotes from just before
            // the halt would trade the moment it resumes, at prices the market has already moved away from,
            // and halt the symbol straight away again.
            if (pulled.add(sym)) {
                for (Exchange.OpenOrder o : ex.openOrders(sym)) {
                    ex.cancel(o.id());
                }
            }
            return;
        }
        pulled.remove(sym);
        long fair = Math.round(m.fair(sym));
        long skew = skew(shares.getOrDefault(sym, startingShares), startingShares);

        for (Exchange.OpenOrder o : ex.openOrders(sym)) {
            ex.cancel(o.id());
        }
        long half = 1 + rnd.nextInt(2);
        for (int i = 0; i < LEVELS; i++) {
            long size = 10 + rnd.nextInt(50);
            ex.place(new Exchange.Order(sym, "BUY", "LIMIT", "GTC", fair + skew - half - i, size));
            ex.place(new Exchange.Order(sym, "SELL", "LIMIT", "GTC", fair + skew + half + i, size));
        }
    }

    /** Ticks to shift quotes by: negative when long (eager to sell), positive when short. */
    static long skew(long holding, long target) {
        if (target <= 0) {
            return 0;
        }
        long s = -Math.round((double) (holding - target) / target * 4 * MAX_SKEW_TICKS);
        return Math.clamp(s, -MAX_SKEW_TICKS, MAX_SKEW_TICKS);
    }
}
