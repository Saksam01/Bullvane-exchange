package dev.bullvane.engine;

public enum OrderType {
    /** Executes at the limit price or better. */
    LIMIT,
    /** Executes against whatever liquidity is on the other side, at any price. Never rests. */
    MARKET
}
