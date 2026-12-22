package dev.bullvane.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * A deliberately naive matcher used as the oracle in differential tests.
 *
 * <p>Resting orders live in one flat list. Every match scans the whole list for the best
 * opposite order (best price, then earliest arrival). It is O(n) per fill and makes no attempt
 * to be fast; the point is that it is short enough to check by reading. The real
 * {@link OrderBook} must produce exactly the same events for any input.
 */
final class ReferenceMatcher {

    private static final class Resting {
        final long id;
        final long account;
        final Side side;
        final long price;
        final long arrival;
        long remaining;

        Resting(long id, long account, Side side, long price, long remaining, long arrival) {
            this.id = id;
            this.account = account;
            this.side = side;
            this.price = price;
            this.remaining = remaining;
            this.arrival = arrival;
        }
    }

    private final List<Resting> resting = new ArrayList<>();
    private long lastSeq = -1;
    private long lastTradeId;
    private long arrivals;

    void process(long seq, Command command, EventSink sink) {
        if (seq <= lastSeq) {
            return;
        }
        lastSeq = seq;
        switch (command) {
            case Command.NewOrder o -> newOrder(seq, o, sink);
            case Command.CancelOrder c -> cancel(seq, c, sink);
            case Command.Halt h -> throw new UnsupportedOperationException("the reference matcher has no circuit breaker");
            case Command.Resume r -> throw new UnsupportedOperationException("the reference matcher has no circuit breaker");
        }
    }

    private void newOrder(long seq, Command.NewOrder o, EventSink sink) {
        if (o.qty() <= 0) {
            sink.rejected(seq, o.orderId(), RejectReason.INVALID_QUANTITY);
            return;
        }
        if (o.type() == OrderType.LIMIT && o.price() <= 0) {
            sink.rejected(seq, o.orderId(), RejectReason.INVALID_PRICE);
            return;
        }
        if (o.type() == OrderType.MARKET && o.tif() == TimeInForce.GTC) {
            sink.rejected(seq, o.orderId(), RejectReason.INVALID_TIME_IN_FORCE);
            return;
        }
        if (find(o.orderId()) != null) {
            sink.rejected(seq, o.orderId(), RejectReason.DUPLICATE_ORDER_ID);
            return;
        }
        boolean market = o.type() == OrderType.MARKET;
        long limit = market ? 0 : o.price();
        sink.accepted(seq, o.orderId(), o.accountId(), o.side(), o.type(), o.tif(), limit, o.qty());

        if (o.tif() == TimeInForce.FOK) {
            long available = 0;
            for (Resting r : resting) {
                if (r.side != o.side() && r.account != o.accountId() && crosses(o.side(), market, limit, r.price)) {
                    available += r.remaining;
                }
            }
            if (available < o.qty()) {
                sink.cancelled(seq, o.orderId(), o.qty(), CancelReason.FOK_UNFILLED);
                return;
            }
        }

        long remaining = o.qty();
        while (remaining > 0) {
            Resting best = null;
            for (Resting r : resting) {
                if (r.side == o.side() || !crosses(o.side(), market, limit, r.price)) {
                    continue;
                }
                if (best == null || better(o.side(), r, best)) {
                    best = r;
                }
            }
            if (best == null) {
                break;
            }
            if (best.account == o.accountId()) {
                resting.remove(best);
                sink.cancelled(seq, best.id, best.remaining, CancelReason.SELF_TRADE);
                continue;
            }
            long fill = Math.min(remaining, best.remaining);
            remaining -= fill;
            best.remaining -= fill;
            sink.trade(seq, ++lastTradeId, best.price, fill, best.id, best.account, o.orderId(), o.accountId(),
                    o.side(), best.remaining, remaining);
            if (best.remaining == 0) {
                resting.remove(best);
            }
        }

        if (remaining == 0) {
            return;
        }
        if (market) {
            sink.cancelled(seq, o.orderId(), remaining, CancelReason.MARKET_REMAINDER);
        } else if (o.tif() == TimeInForce.IOC) {
            sink.cancelled(seq, o.orderId(), remaining, CancelReason.IOC_REMAINDER);
        } else {
            resting.add(new Resting(o.orderId(), o.accountId(), o.side(), limit, remaining, arrivals++));
        }
    }

    private void cancel(long seq, Command.CancelOrder c, EventSink sink) {
        Resting r = find(c.orderId());
        if (r == null) {
            sink.cancelRejected(seq, c.orderId(), RejectReason.UNKNOWN_ORDER);
        } else if (r.account != c.accountId()) {
            sink.cancelRejected(seq, c.orderId(), RejectReason.NOT_OWNER);
        } else {
            resting.remove(r);
            sink.cancelled(seq, r.id, r.remaining, CancelReason.USER);
        }
    }

    /** For a buyer the lower ask is better; for a seller the higher bid. Ties go to the earlier arrival. */
    private static boolean better(Side takerSide, Resting a, Resting b) {
        if (a.price != b.price) {
            return takerSide == Side.BUY ? a.price < b.price : a.price > b.price;
        }
        return a.arrival < b.arrival;
    }

    private static boolean crosses(Side takerSide, boolean market, long limit, long price) {
        return market || (takerSide == Side.BUY ? price <= limit : price >= limit);
    }

    private Resting find(long id) {
        for (Resting r : resting) {
            if (r.id == id) {
                return r;
            }
        }
        return null;
    }

    int orderCount() {
        return resting.size();
    }

    long remaining(long id) {
        Resting r = find(id);
        return r == null ? 0 : r.remaining;
    }

    long bestBid() {
        return resting.stream().filter(r -> r.side == Side.BUY).mapToLong(r -> r.price).max().orElse(0);
    }

    long bestAsk() {
        return resting.stream().filter(r -> r.side == Side.SELL).mapToLong(r -> r.price).min().orElse(0);
    }

    List<Long> liveIds() {
        return resting.stream().map(r -> r.id).toList();
    }
}
