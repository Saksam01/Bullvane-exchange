package dev.bullvane.oms.ledger;

public enum AccountKind {
    /** Free to trade or withdraw. */
    AVAILABLE,
    /** Held by open orders. */
    RESERVED,
    /** Platform source of virtual cash and shares. The only kind allowed to go negative. */
    ISSUANCE,
    /** Platform fee income. */
    FEES
}
