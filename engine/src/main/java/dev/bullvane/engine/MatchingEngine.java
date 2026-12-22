package dev.bullvane.engine;

import java.util.Objects;

/**
 * The matching engine for one symbol: an {@link OrderBook} fed by a sequenced stream of commands.
 *
 * <p>Commands must arrive in increasing sequence order. A command whose sequence number is not
 * above the last one processed is ignored and produces no events. That makes replaying the log
 * after a crash safe: the engine can be handed commands it has already seen. Gaps are allowed,
 * because Kafka offsets on a transactional topic are not contiguous.
 *
 * <p>One instance is owned by one thread. No locks, no I/O, no clock, no randomness: the output
 * is a pure function of the input sequence.
 */
public final class MatchingEngine {

    private final String symbol;
    private final OrderBook book = new OrderBook();
    private final EventSink sink;
    private long lastSeq = -1;
    private long processed;
    private long duplicatesIgnored;

    public MatchingEngine(String symbol, EventSink sink) {
        this.symbol = Objects.requireNonNull(symbol, "symbol");
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Processes one command.
     *
     * @return {@code false} if the command was a duplicate (sequence already processed) and was skipped
     */
    public boolean process(long seq, Command command) {
        if (seq <= lastSeq) {
            duplicatesIgnored++;
            return false;
        }
        lastSeq = seq;
        processed++;
        switch (command) {
            case Command.NewOrder order -> book.newOrder(seq, order, sink);
            case Command.CancelOrder cancel -> book.cancel(seq, cancel, sink);
        }
        return true;
    }

    public String symbol() {
        return symbol;
    }

    public OrderBook book() {
        return book;
    }

    public long lastSeq() {
        return lastSeq;
    }

    public long processed() {
        return processed;
    }

    public long duplicatesIgnored() {
        return duplicatesIgnored;
    }

    /** Fingerprint of the book plus the last sequence number applied. */
    public long stateHash() {
        return Hashing.mix(book.stateHash(), lastSeq);
    }
}
