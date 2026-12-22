package dev.bullvane.oms.exchange;

import dev.bullvane.engine.CancelReason;
import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.HaltReason;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.RejectReason;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;

/** Forwards engine callbacks to a target the engine thread can swap: NOOP while replaying, a collector when live. */
final class SwitchSink implements EventSink {

    EventSink target = EventSink.NOOP;

    @Override
    public void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif, long price, long qty) {
        target.accepted(seq, orderId, accountId, side, type, tif, price, qty);
    }

    @Override
    public void rejected(long seq, long orderId, RejectReason reason) {
        target.rejected(seq, orderId, reason);
    }

    @Override
    public void trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId, long takerOrderId,
                      long takerAccountId, Side takerSide, long makerRemaining, long takerRemaining) {
        target.trade(seq, tradeId, price, qty, makerOrderId, makerAccountId, takerOrderId, takerAccountId, takerSide,
                makerRemaining, takerRemaining);
    }

    @Override
    public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
        target.cancelled(seq, orderId, remainingQty, reason);
    }

    @Override
    public void cancelRejected(long seq, long orderId, RejectReason reason) {
        target.cancelRejected(seq, orderId, reason);
    }

    @Override
    public void halted(long seq, HaltReason reason, long referencePrice, long triggerPrice) {
        target.halted(seq, reason, referencePrice, triggerPrice);
    }

    @Override
    public void resumed(long seq, long referencePrice) {
        target.resumed(seq, referencePrice);
    }
}
