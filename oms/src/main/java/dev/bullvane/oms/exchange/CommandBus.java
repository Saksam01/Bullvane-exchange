package dev.bullvane.oms.exchange;

/** Whatever carries committed outbox commands to the matching engines. */
public interface CommandBus {

    /** Called after an order or cancel commits, so it is sent without waiting for the next poll. */
    void wake();
}
