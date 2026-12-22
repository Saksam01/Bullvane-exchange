package dev.bullvane.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Ticks of Rs 0.05: a price of 1000 is Rs 50.00. Band 500 bps = 5%, window 60 s. */
class CircuitBreakerTest {

    private final RecordingSink sink = new RecordingSink();
    private final MatchingEngine engine = new MatchingEngine("TEST", sink, 500, 60_000);
    private long seq;
    private long time = 1_000_000;

    private List<Event> send(Command c) {
        sink.events.clear();
        engine.process(++seq, time, c);
        return List.copyOf(sink.events);
    }

    private List<Event> limit(long id, long account, Side side, long price, long qty) {
        return send(Command.NewOrder.limit(id, account, side, price, qty));
    }

    @Test
    void aTradeOutsideTheBandHaltsTheSymbolInsteadOfPrinting() {
        limit(1, 1, Side.SELL, 1000, 10);
        limit(2, 2, Side.BUY, 1000, 10);                  // first trade: reference 1000
        assertEquals(1000, engine.book().referencePrice());

        limit(3, 1, Side.SELL, 1040, 5);                  // +4%: inside the band
        limit(4, 1, Side.SELL, 1060, 5);                  // +6%: outside
        List<Event> out = limit(5, 2, Side.BUY, 1100, 20);

        assertEquals(List.of(
                new Event.Accepted(seq, 5, 2, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, 1100, 20),
                new Event.Trade(seq, 2, 1040, 5, 3, 1, 5, 2, Side.BUY, 0, 15),
                new Event.Halted(seq, HaltReason.PRICE_BAND, 1000, 1060),
                new Event.Cancelled(seq, 5, 15, CancelReason.CIRCUIT_BREAKER)), out);
        assertTrue(engine.book().halted());
        assertEquals(5, engine.book().remaining(4), "the order beyond the band is untouched");
        engine.book().checkInvariants();
    }

    @Test
    void whileHaltedNewOrdersAreRejectedButCancelsWork() {
        limit(1, 1, Side.SELL, 1000, 10);
        limit(2, 2, Side.BUY, 1000, 5);
        send(new Command.Halt());

        assertEquals(List.of(new Event.Rejected(seq + 1, 3, RejectReason.SYMBOL_HALTED)), limit(3, 2, Side.BUY, 1000, 1));
        assertEquals(List.of(new Event.Cancelled(seq + 1, 1, 5, CancelReason.USER)), send(new Command.CancelOrder(1, 1)));
        assertEquals(List.of(), send(new Command.Halt()), "halting twice does nothing");
    }

    @Test
    void resumeUsesTheLastPriceInsideTheBand() {
        limit(1, 1, Side.SELL, 1000, 5);
        limit(2, 2, Side.BUY, 1000, 5);                   // reference 1000, last 1000
        limit(3, 1, Side.SELL, 1045, 5);
        limit(4, 2, Side.BUY, 1045, 5);                   // last 1045
        limit(5, 1, Side.SELL, 1095, 5);
        limit(6, 2, Side.BUY, 1095, 5);                   // +9.5% from 1000: halts
        assertTrue(engine.book().halted());

        assertEquals(List.of(new Event.Resumed(seq + 1, 1045)), send(new Command.Resume()));
        assertFalse(engine.book().halted());
        assertEquals(1045, engine.book().referencePrice());
        assertEquals(List.of(), send(new Command.Resume()), "resuming twice does nothing");
        // 1095 is within 5% of 1045, so the resting sell can now trade.
        assertEquals(Event.Trade.class, limit(7, 2, Side.BUY, 1095, 5).get(1).getClass());
    }

    @Test
    void theReferenceRollsForwardOnlyOnceAWindowHasPassed() {
        limit(1, 1, Side.SELL, 1000, 1);
        limit(2, 2, Side.BUY, 1000, 1);                   // reference 1000
        for (long px = 1010; px <= 1040; px += 10) {      // walk up 4% within the window
            limit(px, 1, Side.SELL, px, 1);
            limit(px + 1, 2, Side.BUY, px, 1);
        }
        assertEquals(1000, engine.book().referencePrice(), "same window, same reference");

        time += 60_000;                                   // next window: reference = last price, 1040
        limit(5000, 1, Side.SELL, 1090, 1);               // +4.8% from 1040, +9% from 1000
        List<Event> out = limit(5001, 2, Side.BUY, 1090, 1);
        assertEquals(1040, engine.book().referencePrice());
        assertEquals(Event.Trade.class, out.get(1).getClass(), "allowed against the new reference");
        assertFalse(engine.book().halted());
    }

    @Test
    void aFokThatCouldOnlyFillOutsideTheBandIsCancelledWithoutHalting() {
        limit(1, 1, Side.SELL, 1000, 10);
        limit(2, 2, Side.BUY, 1000, 5);
        limit(3, 1, Side.SELL, 1100, 50);
        List<Event> out = send(new Command.NewOrder(4, 2, Side.BUY, OrderType.LIMIT, TimeInForce.FOK, 1100, 20));
        assertEquals(new Event.Cancelled(seq, 4, 20, CancelReason.FOK_UNFILLED), out.getLast());
        assertFalse(engine.book().halted());
    }

    @Test
    void anEngineWithoutABandOnlyHaltsByHand() {
        RecordingSink s = new RecordingSink();
        MatchingEngine plain = new MatchingEngine("TEST", s);
        plain.process(1, Command.NewOrder.limit(1, 1, Side.SELL, 1000, 1));
        plain.process(2, Command.NewOrder.limit(2, 2, Side.BUY, 1000, 1));
        plain.process(3, Command.NewOrder.limit(3, 1, Side.SELL, 5000, 1));
        plain.process(4, Command.NewOrder.limit(4, 2, Side.BUY, 5000, 1));
        assertFalse(plain.book().halted(), "a 5x move trades when there is no band");
        plain.process(5, new Command.Halt());
        assertTrue(plain.book().halted());
    }
}
