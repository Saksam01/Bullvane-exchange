package dev.bullvane.engine;

import java.util.ArrayList;
import java.util.List;

/** Collects engine callbacks as {@link Event} values. */
final class RecordingSink implements EventSink {

    final List<Event> events = new ArrayList<>();

    List<Event> drain() {
        List<Event> copy = List.copyOf(events);
        events.clear();
        return copy;
    }

    @SuppressWarnings("unchecked")
    <T extends Event> List<T> of(Class<T> type) {
        return (List<T>) events.stream().filter(type::isInstance).toList();
    }

    @Override
    public void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                         long price, long qty) {
        events.add(new Event.Accepted(seq, orderId, accountId, side, type, tif, price, qty));
    }

    @Override
    public void rejected(long seq, long orderId, RejectReason reason) {
        events.add(new Event.Rejected(seq, orderId, reason));
    }

    @Override
    public void trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId,
                      long takerOrderId, long takerAccountId, Side takerSide, long makerRemaining,
                      long takerRemaining) {
        events.add(new Event.Trade(seq, tradeId, price, qty, makerOrderId, makerAccountId, takerOrderId,
                takerAccountId, takerSide, makerRemaining, takerRemaining));
    }

    @Override
    public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
        events.add(new Event.Cancelled(seq, orderId, remainingQty, reason));
    }

    @Override
    public void cancelRejected(long seq, long orderId, RejectReason reason) {
        events.add(new Event.CancelRejected(seq, orderId, reason));
    }

    @Override
    public void halted(long seq, HaltReason reason, long referencePrice, long triggerPrice) {
        events.add(new Event.Halted(seq, reason, referencePrice, triggerPrice));
    }

    @Override
    public void resumed(long seq, long referencePrice) {
        events.add(new Event.Resumed(seq, referencePrice));
    }
}
