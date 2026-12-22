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

    @org.junit.jupiter.api.Test
    void snapshotsAndHaltsSurviveTheRoundTrip() {
        dev.bullvane.engine.MatchingEngine e = new dev.bullvane.engine.MatchingEngine("INFY", dev.bullvane.engine.EventSink.NOOP, 500, 60_000);
        e.process(1, 1_000, dev.bullvane.engine.Command.NewOrder.limit(1, 7, dev.bullvane.engine.Side.BUY, 31_000, 10));
        e.process(2, 2_000, dev.bullvane.engine.Command.NewOrder.limit(2, 8, dev.bullvane.engine.Side.SELL, 31_000, 4));
        e.process(3, 3_000, new dev.bullvane.engine.Command.Halt());
        SnapshotMessage back = Codec.snapshot(Codec.encode(new SnapshotMessage(2, 99, java.util.List.of(e.snapshot()))));
        org.junit.jupiter.api.Assertions.assertEquals(99, back.offset());
        dev.bullvane.engine.MatchingEngine restored = dev.bullvane.engine.MatchingEngine.restore(back.engines().getFirst(), dev.bullvane.engine.EventSink.NOOP);
        org.junit.jupiter.api.Assertions.assertEquals(e.stateHash(), restored.stateHash());
        org.junit.jupiter.api.Assertions.assertTrue(restored.book().halted());

        EventsMessage halted = new EventsMessage("INFY", 3, java.util.List.of(
                new EngineEvent.Halted(dev.bullvane.engine.HaltReason.PRICE_BAND, 31_000, 33_000), new EngineEvent.Resumed(31_000)), null);
        org.junit.jupiter.api.Assertions.assertEquals(halted, Codec.events(Codec.encode(halted)));
        org.junit.jupiter.api.Assertions.assertEquals(new dev.bullvane.engine.Command.Resume(),
                new CommandMessage("INFY", 4, CommandMessage.RESUME, 0, 0, null, null, 0, 0).toCommand());
    }
}
