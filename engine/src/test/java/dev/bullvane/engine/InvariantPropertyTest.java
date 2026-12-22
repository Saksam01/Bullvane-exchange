package dev.bullvane.engine;

import java.util.HashMap;
import java.util.Map;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/**
 * Properties that must hold for any command stream. jqwik runs each one on many random
 * seeds and lengths, and shrinks a failure to the shortest stream that still breaks.
 */
class InvariantPropertyTest {

    /** After every command: book not crossed, level totals right, index consistent. */
    @Property(tries = 300)
    void bookIsAlwaysConsistent(@ForAll long seed, @ForAll @IntRange(min = 1, max = 3_000) int commands,
                                @ForAll @IntRange(min = 1, max = 8) int accounts) {
        MatchingEngine engine = new MatchingEngine("P", EventSink.NOOP);
        RandomOrderFlow flow = new RandomOrderFlow(seed, accounts);
        for (long seq = 1; seq <= commands; seq++) {
            engine.process(seq, flow.next());
            engine.book().checkInvariants();
        }
    }

    /**
     * Every share is accounted for. For each order: quantity = filled + cancelled + still resting.
     * Every trade is at the maker's price, within the taker's limit, between two different
     * accounts, and the remaining quantities it reports are exactly right.
     */
    @Property(tries = 300)
    void everyShareIsAccountedFor(@ForAll long seed, @ForAll @IntRange(min = 1, max = 3_000) int commands) {
        Ledger ledger = new Ledger();
        MatchingEngine engine = new MatchingEngine("P", ledger);
        RandomOrderFlow flow = new RandomOrderFlow(seed, 5);
        for (long seq = 1; seq <= commands; seq++) {
            engine.process(seq, flow.next());
        }
        // Whatever is still open must be exactly what rests in the book.
        int open = 0;
        for (Map.Entry<Long, OpenOrder> e : ledger.open.entrySet()) {
            check(e.getValue().remaining == engine.book().remaining(e.getKey()),
                    "order " + e.getKey() + " open " + e.getValue().remaining + " but book has " + engine.book().remaining(e.getKey()));
            open++;
        }
        check(open == engine.book().orderCount(), "open orders " + open + " vs book " + engine.book().orderCount());
        check(ledger.boughtByAccount.values().stream().mapToLong(Long::longValue).sum() == 0,
                "net shares across all accounts must be zero");
    }

    /** Same input, same output: two engines fed the same stream end in the same state. */
    @Property(tries = 100)
    void replayIsDeterministic(@ForAll long seed, @ForAll @IntRange(min = 1, max = 3_000) int commands) {
        MatchingEngine a = new MatchingEngine("P", EventSink.NOOP);
        MatchingEngine b = new MatchingEngine("P", EventSink.NOOP);
        RandomOrderFlow flowA = new RandomOrderFlow(seed, 5);
        RandomOrderFlow flowB = new RandomOrderFlow(seed, 5);
        for (long seq = 1; seq <= commands; seq++) {
            a.process(seq, flowA.next());
            b.process(seq, flowB.next());
        }
        check(a.stateHash() == b.stateHash(), "state hashes differ");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class OpenOrder {
        final Side side;
        final boolean market;
        final long limit;
        long remaining;

        OpenOrder(Side side, boolean market, long limit, long remaining) {
            this.side = side;
            this.market = market;
            this.limit = limit;
            this.remaining = remaining;
        }
    }

    /** Tracks every accepted order's open quantity from the event stream alone. */
    private static final class Ledger implements EventSink {
        final Map<Long, OpenOrder> open = new HashMap<>();
        final Map<Long, Long> boughtByAccount = new HashMap<>();

        @Override
        public void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                             long price, long qty) {
            check(!open.containsKey(orderId), "accepted id " + orderId + " while it is still open");
            open.put(orderId, new OpenOrder(side, type == OrderType.MARKET, price, qty));
        }

        @Override
        public void rejected(long seq, long orderId, RejectReason reason) {
        }

        @Override
        public void trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId,
                          long takerOrderId, long takerAccountId, Side takerSide, long makerRemaining,
                          long takerRemaining) {
            OpenOrder maker = open.get(makerOrderId);
            OpenOrder taker = open.get(takerOrderId);
            check(maker != null && taker != null, "trade " + tradeId + " between orders that are not open");
            check(qty > 0, "trade " + tradeId + " has quantity " + qty);
            check(makerAccountId != takerAccountId, "self trade " + tradeId);
            check(maker.side != taker.side && taker.side == takerSide, "trade " + tradeId + " sides wrong");
            check(price == maker.limit, "trade " + tradeId + " not at the maker's price");
            if (!taker.market) {
                check(takerSide == Side.BUY ? price <= taker.limit : price >= taker.limit,
                        "trade " + tradeId + " at " + price + " breaks the taker's limit " + taker.limit);
            }
            maker.remaining -= qty;
            taker.remaining -= qty;
            check(maker.remaining == makerRemaining && taker.remaining == takerRemaining,
                    "trade " + tradeId + " reports wrong remaining quantity");
            check(maker.remaining >= 0 && taker.remaining >= 0, "overfilled in trade " + tradeId);
            if (maker.remaining == 0) {
                open.remove(makerOrderId);
            }
            if (taker.remaining == 0) {
                open.remove(takerOrderId);
            }
            long buyer = takerSide == Side.BUY ? takerAccountId : makerAccountId;
            long seller = takerSide == Side.BUY ? makerAccountId : takerAccountId;
            boughtByAccount.merge(buyer, qty, Long::sum);
            boughtByAccount.merge(seller, -qty, Long::sum);
        }

        @Override
        public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
            OpenOrder o = open.remove(orderId);
            check(o != null, "cancelled order " + orderId + " that is not open");
            check(o.remaining == remainingQty, "order " + orderId + " cancelled with " + remainingQty
                    + " but " + o.remaining + " was open");
        }

        @Override
        public void cancelRejected(long seq, long orderId, RejectReason reason) {
        }

        @Override
        public void halted(long seq, HaltReason reason, long referencePrice, long triggerPrice) {
        }

        @Override
        public void resumed(long seq, long referencePrice) {
        }
    }
}
