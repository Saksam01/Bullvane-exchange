package dev.bullvane.engine;

public enum TimeInForce {
    /** Good till cancelled: an unfilled remainder rests in the book. LIMIT orders only. */
    GTC,
    /** Immediate or cancel: fill what is possible now, cancel the rest. */
    IOC,
    /** Fill or kill: fill the whole quantity now, or nothing at all. */
    FOK
}
