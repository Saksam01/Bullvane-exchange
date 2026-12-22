package dev.bullvane.engineservice;

/** A consistent snapshot of one symbol's book, published by its engine thread after every batch. */
public record SymbolStatus(String symbol, int partition, long lastSeq, int restingOrders, long bestBid,
                           long bestAsk, long lastTradeId, String stateHash, boolean halted, long referencePrice) {
}
