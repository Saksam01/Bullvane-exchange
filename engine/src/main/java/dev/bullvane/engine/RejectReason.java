package dev.bullvane.engine;

public enum RejectReason {
    INVALID_QUANTITY,
    INVALID_PRICE,
    /** MARKET orders cannot rest, so they must be IOC or FOK. */
    INVALID_TIME_IN_FORCE,
    /** An order with this id is already live in the book. */
    DUPLICATE_ORDER_ID,
    /** Cancel for an order that is not live (never existed, filled or already cancelled). */
    UNKNOWN_ORDER,
    /** Cancel sent by an account that does not own the order. */
    NOT_OWNER,
    /** Trading in the symbol is halted (circuit breaker or operator). */
    SYMBOL_HALTED
}
