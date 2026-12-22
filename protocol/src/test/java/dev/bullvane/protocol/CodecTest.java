package dev.bullvane.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.bullvane.engine.CancelReason;
import dev.bullvane.engine.RejectReason;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import java.util.List;
import org.junit.jupiter.api.Test;

class CodecTest {

    @Test
    void commandsRoundTrip() {
        CommandMessage c = new CommandMessage("INFY", 42, CommandMessage.NEW_ORDER, 7, 3, Side.BUY, TimeInForce.IOC, 31226, 10);
        assertEquals(c, Codec.command(Codec.encode(c)));
    }

    @Test
    void everyEventTypeRoundTrips() {
        EventsMessage m = new EventsMessage("INFY", 42, List.of(
                new EngineEvent.Accepted(7),
                new EngineEvent.Trade(1, 31226, 10, 5, 2, 7, 3, Side.BUY),
                new EngineEvent.Cancelled(7, 4, CancelReason.IOC_REMAINDER),
                new EngineEvent.Rejected(8, RejectReason.DUPLICATE_ORDER_ID),
                new EngineEvent.CancelRejected(9, RejectReason.UNKNOWN_ORDER)),
                List.of(new Level(Side.BUY, 31220, 50), new Level(Side.SELL, 31226, 0)));
        assertEquals(m, Codec.events(Codec.encode(m)));
    }
}
