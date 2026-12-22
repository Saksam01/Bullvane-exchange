package dev.bullvane.engine;

/** Engine output as values, so tests can compare whole event streams with {@code equals}. */
sealed interface Event {

    long seq();

    record Accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                    long price, long qty) implements Event {
    }

    record Rejected(long seq, long orderId, RejectReason reason) implements Event {
    }

    record Trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId,
                 long takerOrderId, long takerAccountId, Side takerSide, long makerRemaining,
                 long takerRemaining) implements Event {
    }

    record Cancelled(long seq, long orderId, long remainingQty, CancelReason reason) implements Event {
    }

    record CancelRejected(long seq, long orderId, RejectReason reason) implements Event {
    }

    record Halted(long seq, HaltReason reason, long referencePrice, long triggerPrice) implements Event {
    }

    record Resumed(long seq, long referencePrice) implements Event {
    }
}
