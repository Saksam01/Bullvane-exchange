package dev.bullvane.engine;

/**
 * Input to the engine. Commands arrive already sequenced (in production the
 * sequence number is the Kafka offset of the command on the symbol's partition).
 *
 * <p>Prices are in ticks (1 tick = Rs 0.05) and quantities in shares, both as
 * {@code long}, so every calculation inside the engine is exact integer arithmetic.
 */
public sealed interface Command permits Command.NewOrder, Command.CancelOrder {

    long orderId();

    long accountId();

    /** {@code price} is ignored for MARKET orders. */
    record NewOrder(long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                    long price, long qty) implements Command {

        public static NewOrder limit(long orderId, long accountId, Side side, long price, long qty) {
            return new NewOrder(orderId, accountId, side, OrderType.LIMIT, TimeInForce.GTC, price, qty);
        }

        public static NewOrder market(long orderId, long accountId, Side side, long qty) {
            return new NewOrder(orderId, accountId, side, OrderType.MARKET, TimeInForce.IOC, 0, qty);
        }
    }

    record CancelOrder(long orderId, long accountId) implements Command {
    }
}
