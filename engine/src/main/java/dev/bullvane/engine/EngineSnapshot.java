package dev.bullvane.engine;

/**
 * The complete state of one {@link MatchingEngine}: enough to rebuild it exactly, without replaying the
 * commands that produced it. Resting orders are listed per side in priority order (best price first, oldest
 * first within a price) as {@code [orderId, accountId, price, remaining]} quadruples.
 *
 * <p>{@code stateHash} is the engine's hash when the snapshot was taken. {@link MatchingEngine#restore}
 * recomputes it from the restored state and refuses a snapshot that doesn't match.
 */
public record EngineSnapshot(String symbol, long lastSeq, long processed, long lastTradeId,
                             int bandBps, long windowMillis, long referencePrice, long windowStart,
                             long lastTradePrice, boolean halted,
                             long[] bids, long[] asks, long stateHash) {
}
