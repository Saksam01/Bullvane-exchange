package dev.bullvane.bots;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class FakeMarket implements Market {

    final List<String> symbols;
    final Map<String, Double> fair = new HashMap<>();
    final Map<String, long[]> top = new HashMap<>();
    final java.util.Set<String> halted = new java.util.HashSet<>();

    FakeMarket(String... symbols) {
        this.symbols = List.of(symbols);
        for (String s : symbols) {
            fair.put(s, 10_000.0);
        }
    }

    void quote(String s, long bid, long ask) {
        top.put(s, new long[]{bid, ask, (bid + ask) / 2});
    }

    @Override
    public List<String> symbols() {
        return symbols;
    }

    @Override
    public double fair(String symbol) {
        return fair.get(symbol);
    }

    @Override
    public long bestBid(String symbol) {
        return top.getOrDefault(symbol, new long[3])[0];
    }

    @Override
    public long bestAsk(String symbol) {
        return top.getOrDefault(symbol, new long[3])[1];
    }

    @Override
    public boolean halted(String symbol) {
        return halted.contains(symbol);
    }

    @Override
    public long last(String symbol) {
        return top.getOrDefault(symbol, new long[3])[2];
    }
}
