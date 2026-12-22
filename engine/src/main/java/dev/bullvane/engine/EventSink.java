package dev.bullvane.engine;

/**
 * Output of the engine. Callbacks instead of event objects keep the hot path
 * free of allocation; an adapter turns them into Kafka records downstream.
 *
 * <p>Every callback carries the sequence number of the command that caused it.
 * For one command the engine emits, in order: {@code accepted} or {@code rejected};
 * then zero or more {@code trade} and self-trade {@code cancelled} events in the
 * order they happened; then at most one {@code cancelled} for the incoming order.
 * A LIMIT GTC order with no final {@code cancelled} is resting in the book.
 */
public interface EventSink {

    void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                  long price, long qty);

    void rejected(long seq, long orderId, RejectReason reason);

    /**
     * One execution. It always happens at the resting (maker) order's price.
     * {@code makerRemaining} / {@code takerRemaining} are the open quantities
     * after this fill; zero means that order is now fully filled.
     */
    void trade(long seq, long tradeId, long price, long qty,
               long makerOrderId, long makerAccountId, long takerOrderId, long takerAccountId,
               Side takerSide, long makerRemaining, long takerRemaining);

    void cancelled(long seq, long orderId, long remainingQty, CancelReason reason);

    void cancelRejected(long seq, long orderId, RejectReason reason);

    /** Trading stopped. {@code triggerPrice} is the price that would have printed (0 for a manual halt). */
    void halted(long seq, HaltReason reason, long referencePrice, long triggerPrice);

    /** Trading resumed with this reference price (0 if the symbol has never traded). */
    void resumed(long seq, long referencePrice);

    EventSink NOOP = new EventSink() {
        @Override
        public void accepted(long seq, long orderId, long accountId, Side side, OrderType type,
                             TimeInForce tif, long price, long qty) {
        }

        @Override
        public void rejected(long seq, long orderId, RejectReason reason) {
        }

        @Override
        public void trade(long seq, long tradeId, long price, long qty, long makerOrderId,
                          long makerAccountId, long takerOrderId, long takerAccountId, Side takerSide,
                          long makerRemaining, long takerRemaining) {
        }

        @Override
        public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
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
    };
}
