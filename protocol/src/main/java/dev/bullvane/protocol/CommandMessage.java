package dev.bullvane.protocol;

import dev.bullvane.engine.Command;
import dev.bullvane.engine.OrderType;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;

/**
 * A sequenced engine command as it travels on {@value Topics#COMMANDS}. MARKET orders have already been
 * turned into protected IOC/FOK limits by the order service, so the engine only ever sees LIMIT.
 *
 * <p>The command's time is the Kafka record's timestamp: written once with the record, the same on every
 * replay. HALT and RESUME carry no order ({@code orderId} and {@code userId} are 0).
 */
public record CommandMessage(String symbol, long seq, String type, long orderId, long userId,
                             Side side, TimeInForce tif, long price, long qty) {

    public static final String NEW_ORDER = "NEW_ORDER";
    public static final String CANCEL = "CANCEL";
    public static final String HALT = "HALT";
    public static final String RESUME = "RESUME";

    public Command toCommand() {
        return switch (type) {
            case CANCEL -> new Command.CancelOrder(orderId, userId);
            case HALT -> new Command.Halt();
            case RESUME -> new Command.Resume();
            default -> new Command.NewOrder(orderId, userId, side, OrderType.LIMIT, tif, price, qty);
        };
    }
}
