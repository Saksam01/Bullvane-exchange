package dev.bullvane.protocol;

import dev.bullvane.engine.Command;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;

/**
 * A sequenced engine command as it travels on {@value Topics#COMMANDS}. MARKET orders have already been
 * turned into protected IOC/FOK limits by the order service, so the engine only ever sees LIMIT.
 */
public record CommandMessage(String symbol, long seq, String type, long orderId, long userId,
                             Side side, TimeInForce tif, long price, long qty) {

    public static final String NEW_ORDER = "NEW_ORDER";
    public static final String CANCEL = "CANCEL";

    public Command toCommand() {
        return CANCEL.equals(type)
                ? new Command.CancelOrder(orderId, userId)
                : new Command.NewOrder(orderId, userId, side, OrderType.LIMIT, tif, price, qty);
    }
}
