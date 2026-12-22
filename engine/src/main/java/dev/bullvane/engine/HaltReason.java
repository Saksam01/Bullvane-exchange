package dev.bullvane.engine;

public enum HaltReason {
    /** A trade would have printed outside the price band around the reference price. */
    PRICE_BAND,
    /** An operator halted the symbol. */
    MANUAL
}
