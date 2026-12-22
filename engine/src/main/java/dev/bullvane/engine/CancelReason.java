package dev.bullvane.engine;

public enum CancelReason {
    /** The owner cancelled a resting order. */
    USER,
    /** Unfilled part of a LIMIT IOC order. */
    IOC_REMAINDER,
    /** Unfilled part of a MARKET order: the other side ran out of liquidity. */
    MARKET_REMAINDER,
    /** A FOK order could not be filled in full, so nothing was filled. */
    FOK_UNFILLED,
    /** A resting order was removed because the same account sent an order that would trade with it. */
    SELF_TRADE,
    /** The rest of an order whose next fill would have printed outside the price band, halting the symbol. */
    CIRCUIT_BREAKER
}
