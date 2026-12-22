package dev.bullvane.oms.ledger;

/** One line of a journal entry: add {@code amount} (may be negative) to an account. */
public record Posting(long accountId, String asset, long amount) {
}
