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
    /** Passed as a command's time when it has none: the circuit breaker's window then never rolls. */
    public static final long NO_TIME = -1;

    private final OrderBook book = new OrderBook();
    private final EventSink sink;
    private long lastSeq = -1;
    private long processed;
    private long duplicatesIgnored;

    /** An engine with no price band (manual halts still work). */
    public MatchingEngine(String symbol, EventSink sink) {
        this(symbol, sink, 0, Long.MAX_VALUE);
    }

    /**
     * An engine with a circuit breaker: trades may only print within {@code bandBps} of the reference price,
     * which rolls to the latest trade price every {@code windowMillis} of command time.
     */
    public MatchingEngine(String symbol, EventSink sink, int bandBps, long windowMillis) {
        this.symbol = Objects.requireNonNull(symbol, "symbol");
        this.sink = Objects.requireNonNull(sink, "sink");
        book.breaker = bandBps == 0 && windowMillis == Long.MAX_VALUE
                ? CircuitBreaker.disabled() : new CircuitBreaker(bandBps, windowMillis);
    }

    /** Processes a command that carries no time. */
    public boolean process(long seq, Command command) {
        return process(seq, NO_TIME, command);
    }

    /**
     * Processes one command. {@code time} is the command's own timestamp from the log (epoch millis),
     * never the current time, so a replay behaves identically.
     *
     * @return {@code false} if the command was a duplicate (sequence already processed) and was skipped
     */
    public boolean process(long seq, long time, Command command) {
        if (seq <= lastSeq) {
            duplicatesIgnored++;
            return false;
        }
        lastSeq = seq;
        processed++;
        book.breaker.roll(time);
        switch (command) {
            case Command.NewOrder order -> book.newOrder(seq, order, sink);
            case Command.CancelOrder cancel -> book.cancel(seq, cancel, sink);
            case Command.Halt halt -> book.halt(seq, sink);
            case Command.Resume resume -> book.resume(seq, time, sink);
        }
        return true;
    }

    /** The engine's full state. Cheap: proportional to the number of resting orders. */
    public EngineSnapshot snapshot() {
        CircuitBreaker b = book.breaker;
        return new EngineSnapshot(symbol, lastSeq, processed, book.lastTradeId(),
                b.bandBps, b.windowMillis, b.reference, b.windowStart, b.lastTradePrice, b.halted,
                book.dump(Side.BUY), book.dump(Side.SELL), stateHash());
    }

    /**
     * Rebuilds an engine from a snapshot. Its state hash must equal the one recorded in the snapshot;
     * otherwise the snapshot is corrupt or from incompatible code, and this throws so the caller can fall
     * back to replaying the full log.
     */
    public static MatchingEngine restore(EngineSnapshot s, EventSink sink) {
        MatchingEngine e = new MatchingEngine(s.symbol(), sink, s.bandBps(), s.windowMillis());
        CircuitBreaker b = e.book.breaker;
        b.reference = s.referencePrice();
        b.windowStart = s.windowStart();
        b.lastTradePrice = s.lastTradePrice();
        b.halted = s.halted();
        e.book.lastTradeId(s.lastTradeId());
        e.book.load(Side.BUY, s.bids());
        e.book.load(Side.SELL, s.asks());
        e.lastSeq = s.lastSeq();
        e.processed = s.processed();
        if (e.stateHash() != s.stateHash()) {
            throw new IllegalStateException("snapshot of " + s.symbol() + " at seq " + s.lastSeq()
                    + " restores to hash " + Long.toHexString(e.stateHash()) + ", expected " + Long.toHexString(s.stateHash()));
        }
        return e;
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
