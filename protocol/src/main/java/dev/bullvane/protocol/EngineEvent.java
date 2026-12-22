package dev.bullvane.protocol;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import dev.bullvane.engine.CancelReason;
import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.RejectReason;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import java.util.ArrayList;
import java.util.List;

/** What the engine did with one command, as values that can be serialised and settled. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = EngineEvent.Accepted.class, name = "ACCEPTED"),
        @JsonSubTypes.Type(value = EngineEvent.Rejected.class, name = "REJECTED"),
        @JsonSubTypes.Type(value = EngineEvent.Trade.class, name = "TRADE"),
        @JsonSubTypes.Type(value = EngineEvent.Cancelled.class, name = "CANCELLED"),
        @JsonSubTypes.Type(value = EngineEvent.CancelRejected.class, name = "CANCEL_REJECTED")})
public sealed interface EngineEvent {

    record Accepted(long orderId) implements EngineEvent {
    }

    record Rejected(long orderId, RejectReason reason) implements EngineEvent {
    }

    record Trade(long tradeId, long price, long qty, long makerOrderId, long makerUserId,
                 long takerOrderId, long takerUserId, Side takerSide) implements EngineEvent {
    }

    record Cancelled(long orderId, long remaining, CancelReason reason) implements EngineEvent {
    }

    record CancelRejected(long orderId, RejectReason reason) implements EngineEvent {
    }

    /** Collects the callbacks of one {@code process} call. Owned by one engine thread. */
    final class Collector implements EventSink {
        private final List<EngineEvent> events = new ArrayList<>();

        public List<EngineEvent> drain() {
            List<EngineEvent> copy = List.copyOf(events);
            events.clear();
            return copy;
        }

        @Override
        public void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                             long price, long qty) {
            events.add(new Accepted(orderId));
        }

        @Override
        public void rejected(long seq, long orderId, RejectReason reason) {
            events.add(new Rejected(orderId, reason));
        }

        @Override
        public void trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId,
                          long takerOrderId, long takerAccountId, Side takerSide, long makerRemaining,
                          long takerRemaining) {
            events.add(new Trade(tradeId, price, qty, makerOrderId, makerAccountId, takerOrderId, takerAccountId, takerSide));
        }

        @Override
        public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
            events.add(new Cancelled(orderId, remainingQty, reason));
        }

        @Override
        public void cancelRejected(long seq, long orderId, RejectReason reason) {
            events.add(new CancelRejected(orderId, reason));
        }
    }
}
