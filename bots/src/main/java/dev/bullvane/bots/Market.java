package dev.bullvane.bots;

import java.util.List;

/** What bots know about prices, in ticks of Rs 0.05. Best bid/ask/last are 0 when unknown. */
public interface Market {

    List<String> symbols();

    /** The "true" value bots lean towards: a random walk with occasional jumps, standing in for news. */
    double fair(String symbol);

    long bestBid(String symbol);

    long bestAsk(String symbol);

    long last(String symbol);

    /** True while trading in the symbol is halted: bots leave it alone until it resumes. */
    default boolean halted(String symbol) {
        return false;
    }

    /** The symbols that are trading right now. */
    default List<String> tradable() {
        return symbols().stream().filter(s -> !halted(s)).toList();
    }

    /** Mid of the book if both sides exist, else the last trade, else fair value. */
    default long mid(String symbol) {
        long b = bestBid(symbol);
        long a = bestAsk(symbol);
        if (b > 0 && a > 0) {
            return (a + b) / 2;
        }
        long l = last(symbol);
        return l > 0 ? l : Math.round(fair(symbol));
    }
}
