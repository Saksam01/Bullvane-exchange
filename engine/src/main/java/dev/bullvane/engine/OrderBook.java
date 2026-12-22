package dev.bullvane.engine;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The order book for one symbol and the matching rules that act on it.
 *
 * <p>Rules:
 * <ul>
 *   <li><b>Price-time priority.</b> The best price trades first; within a price, the oldest order.</li>
 *   <li><b>Trades happen at the resting order's price</b>, so an aggressive order gets any price improvement.</li>
 *   <li><b>Partial fills.</b> An incoming order sweeps levels until it is filled or no longer crosses.
 *       A LIMIT GTC remainder rests; IOC and MARKET remainders are cancelled.</li>
 *   <li><b>FOK</b> checks first that enough liquidity exists; if not, nothing trades.</li>
 *   <li><b>Self-trade prevention.</b> If the incoming order would trade with a resting order of the same
 *       account, the resting order is cancelled and matching continues.</li>
 * </ul>
 *
 * <p>Not thread-safe by design: exactly one thread owns a book. That is what makes matching
 * deterministic and lock-free.
 */
public final class OrderBook {

    /** Returned by {@link #bestBid()} / {@link #bestAsk()} when that side is empty. Real prices are &gt; 0. */
    public static final long NO_PRICE = 0;

    private final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    private final Map<Long, Order> live = new HashMap<>();
    private long lastTradeId;

    // ---------------------------------------------------------------- commands

    void newOrder(long seq, Command.NewOrder cmd, EventSink sink) {
        RejectReason invalid = validate(cmd);
        if (invalid != null) {
            sink.rejected(seq, cmd.orderId(), invalid);
            return;
        }
        boolean market = cmd.type() == OrderType.MARKET;
        long limit = market ? NO_PRICE : cmd.price();
        sink.accepted(seq, cmd.orderId(), cmd.accountId(), cmd.side(), cmd.type(), cmd.tif(), limit, cmd.qty());

        if (cmd.tif() == TimeInForce.FOK
                && fillableQty(cmd.side(), market, limit, cmd.accountId(), cmd.qty()) < cmd.qty()) {
            sink.cancelled(seq, cmd.orderId(), cmd.qty(), CancelReason.FOK_UNFILLED);
            return;
        }

        long remaining = match(seq, cmd, market, limit, sink);
        if (remaining == 0) {
            return;
        }
        if (market) {
            sink.cancelled(seq, cmd.orderId(), remaining, CancelReason.MARKET_REMAINDER);
        } else if (cmd.tif() == TimeInForce.IOC) {
            sink.cancelled(seq, cmd.orderId(), remaining, CancelReason.IOC_REMAINDER);
        } else {
            rest(new Order(cmd.orderId(), cmd.accountId(), cmd.side(), limit, remaining));
        }
    }

    void cancel(long seq, Command.CancelOrder cmd, EventSink sink) {
        Order order = live.get(cmd.orderId());
        if (order == null) {
            sink.cancelRejected(seq, cmd.orderId(), RejectReason.UNKNOWN_ORDER);
            return;
        }
        if (order.accountId != cmd.accountId()) {
            sink.cancelRejected(seq, cmd.orderId(), RejectReason.NOT_OWNER);
            return;
        }
        long remaining = order.remaining;
        removeResting(order);
        sink.cancelled(seq, order.id, remaining, CancelReason.USER);
    }

    // ---------------------------------------------------------------- matching

    private RejectReason validate(Command.NewOrder cmd) {
        if (cmd.qty() <= 0) {
            return RejectReason.INVALID_QUANTITY;
        }
        if (cmd.type() == OrderType.LIMIT && cmd.price() <= 0) {
            return RejectReason.INVALID_PRICE;
        }
        if (cmd.type() == OrderType.MARKET && cmd.tif() == TimeInForce.GTC) {
            return RejectReason.INVALID_TIME_IN_FORCE;
        }
        if (live.containsKey(cmd.orderId())) {
            return RejectReason.DUPLICATE_ORDER_ID;
        }
        return null;
    }

    /** Returns the quantity still open after matching. */
    private long match(long seq, Command.NewOrder cmd, boolean market, long limit, EventSink sink) {
        TreeMap<Long, PriceLevel> opposite = cmd.side() == Side.BUY ? asks : bids;
        long remaining = cmd.qty();

        while (remaining > 0 && !opposite.isEmpty()) {
            PriceLevel level = opposite.firstEntry().getValue();
            if (!market && !crosses(cmd.side(), limit, level.price)) {
                break;
            }
            Order maker = level.head;

            if (maker.accountId == cmd.accountId()) {
                long makerRemaining = maker.remaining;
                removeResting(maker);
                sink.cancelled(seq, maker.id, makerRemaining, CancelReason.SELF_TRADE);
                continue;
            }

            long fill = Math.min(remaining, maker.remaining);
            remaining -= fill;
            maker.remaining -= fill;
            level.totalQty -= fill;
            sink.trade(seq, ++lastTradeId, level.price, fill,
                    maker.id, maker.accountId, cmd.orderId(), cmd.accountId(),
                    cmd.side(), maker.remaining, remaining);

            if (maker.remaining == 0) {
                removeResting(maker);
            }
        }
        return remaining;
    }

    /**
     * Quantity the incoming order could fill right now, ignoring the account's own resting
     * orders (self-trade prevention would cancel those instead of trading). Stops counting
     * once {@code wanted} is reached.
     */
    private long fillableQty(Side side, boolean market, long limit, long accountId, long wanted) {
        TreeMap<Long, PriceLevel> opposite = side == Side.BUY ? asks : bids;
        long total = 0;
        for (PriceLevel level : opposite.values()) {
            if (!market && !crosses(side, limit, level.price)) {
                break;
            }
            for (Order o = level.head; o != null; o = o.next) {
                if (o.accountId != accountId) {
                    total += o.remaining;
                    if (total >= wanted) {
                        return total;
                    }
                }
            }
        }
        return total;
    }

    private static boolean crosses(Side takerSide, long limit, long restingPrice) {
        return takerSide == Side.BUY ? restingPrice <= limit : restingPrice >= limit;
    }

    private void rest(Order order) {
        TreeMap<Long, PriceLevel> side = order.side == Side.BUY ? bids : asks;
        side.computeIfAbsent(order.price, PriceLevel::new).append(order);
        live.put(order.id, order);
    }

    private void removeResting(Order order) {
        PriceLevel level = order.level;
        level.remove(order);
        if (level.isEmpty()) {
            (order.side == Side.BUY ? bids : asks).remove(level.price);
        }
        live.remove(order.id);
    }

    // ---------------------------------------------------------------- queries

    public long bestBid() {
        return bids.isEmpty() ? NO_PRICE : bids.firstKey();
    }

    public long bestAsk() {
        return asks.isEmpty() ? NO_PRICE : asks.firstKey();
    }

    /** Number of live resting orders. */
    public int orderCount() {
        return live.size();
    }

    public long lastTradeId() {
        return lastTradeId;
    }

    /**
     * Level-2 view of one side, best price first. Fills the arrays and returns how many
     * levels were written (at most {@code prices.length}).
     */
    public int depth(Side side, long[] prices, long[] quantities) {
        int n = 0;
        for (PriceLevel level : (side == Side.BUY ? bids : asks).values()) {
            if (n == prices.length) {
                break;
            }
            prices[n] = level.price;
            quantities[n] = level.totalQty;
            n++;
        }
        return n;
    }

    /** Open quantity of a live order, or 0 if it is not resting. */
    public long remaining(long orderId) {
        Order o = live.get(orderId);
        return o == null ? 0 : o.remaining;
    }

    /**
     * A 64-bit fingerprint of the whole book: every resting order in priority order, plus the
     * trade counter. Two books built from the same commands have the same hash; crash recovery
     * uses this to prove a rebuilt book matches the one that died.
     */
    public long stateHash() {
        long h = Hashing.SEED;
        h = Hashing.mix(h, lastTradeId);
        h = hashSide(h, bids);
        h = Hashing.mix(h, -1);
        h = hashSide(h, asks);
        return h;
    }

    private static long hashSide(long h, TreeMap<Long, PriceLevel> side) {
        for (PriceLevel level : side.values()) {
            h = Hashing.mix(h, level.price);
            for (Order o = level.head; o != null; o = o.next) {
                h = Hashing.mix(h, o.id);
                h = Hashing.mix(h, o.accountId);
                h = Hashing.mix(h, o.remaining);
            }
        }
        return h;
    }

    /**
     * Checks the book's internal consistency and throws if anything is wrong. Used by tests
     * after every command; cheap enough to call in a debug build too.
     */
    void checkInvariants() {
        if (!bids.isEmpty() && !asks.isEmpty() && bids.firstKey() >= asks.firstKey()) {
            throw new IllegalStateException("crossed book: bid " + bids.firstKey() + " >= ask " + asks.firstKey());
        }
        int counted = checkSide(bids, Side.BUY) + checkSide(asks, Side.SELL);
        if (counted != live.size()) {
            throw new IllegalStateException("index has " + live.size() + " orders, levels hold " + counted);
        }
    }

    private int checkSide(TreeMap<Long, PriceLevel> side, Side expected) {
        int count = 0;
        for (PriceLevel level : side.values()) {
            if (level.isEmpty()) {
                throw new IllegalStateException("empty level left in book at " + level.price);
            }
            long sum = 0;
            int n = 0;
            Order prev = null;
            for (Order o = level.head; o != null; o = o.next) {
                if (o.remaining <= 0) {
                    throw new IllegalStateException("order " + o.id + " rests with qty " + o.remaining);
                }
                if (o.side != expected || o.price != level.price || o.level != level || o.prev != prev) {
                    throw new IllegalStateException("order " + o.id + " is linked into the wrong place");
                }
                if (live.get(o.id) != o) {
                    throw new IllegalStateException("order " + o.id + " missing from index");
                }
                sum += o.remaining;
                n++;
                prev = o;
            }
            if (level.tail != prev || sum != level.totalQty || n != level.orderCount) {
                throw new IllegalStateException("level " + level.price + " totals are wrong");
            }
            count += n;
        }
        return count;
    }
}
