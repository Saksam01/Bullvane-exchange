package dev.bullvane.engine;

import static dev.bullvane.engine.Side.BUY;
import static dev.bullvane.engine.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engine.Command.CancelOrder;
import dev.bullvane.engine.Command.NewOrder;
import dev.bullvane.engine.Event.Accepted;
import dev.bullvane.engine.Event.CancelRejected;
import dev.bullvane.engine.Event.Cancelled;
import dev.bullvane.engine.Event.Rejected;
import dev.bullvane.engine.Event.Trade;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class MatchingEngineTest {

    // Accounts
    static final long ALICE = 1, BOB = 2, CAROL = 3, DAVE = 4;

    final RecordingSink sink = new RecordingSink();
    final MatchingEngine engine = new MatchingEngine("INFY", sink);
    long seq;

    /** Sends a command and returns only the events it produced. */
    List<Event> send(Command command) {
        sink.events.clear();
        engine.process(++seq, command);
        engine.book().checkInvariants();
        return sink.drain();
    }

    List<Event> limit(long id, long account, Side side, long price, long qty) {
        return send(NewOrder.limit(id, account, side, price, qty));
    }

    List<Event> order(long id, long account, Side side, OrderType type, TimeInForce tif, long price, long qty) {
        return send(new NewOrder(id, account, side, type, tif, price, qty));
    }

    List<Event> market(long id, long account, Side side, long qty) {
        return send(NewOrder.market(id, account, side, qty));
    }

    Accepted accepted(long id, long account, Side side, long price, long qty) {
        return new Accepted(seq, id, account, side, OrderType.LIMIT, TimeInForce.GTC, price, qty);
    }

    Trade trade(long tradeId, long price, long qty, long maker, long makerAcct, long taker, long takerAcct,
                Side takerSide, long makerLeft, long takerLeft) {
        return new Trade(seq, tradeId, price, qty, maker, makerAcct, taker, takerAcct, takerSide, makerLeft, takerLeft);
    }

    @AfterEach
    void bookIsConsistent() {
        engine.book().checkInvariants();
    }

    @Nested
    @DisplayName("Limit orders")
    class Limits {

        @Test
        void restsWhenNothingCrosses() {
            List<Event> first = limit(1, ALICE, BUY, 100, 10);
            assertEquals(List.of(accepted(1, ALICE, BUY, 100, 10)), first);
            List<Event> second = limit(2, BOB, SELL, 101, 5);
            assertEquals(List.of(accepted(2, BOB, SELL, 101, 5)), second);

            assertEquals(100, engine.book().bestBid());
            assertEquals(101, engine.book().bestAsk());
            assertEquals(2, engine.book().orderCount());
        }

        @Test
        void tradesAtTheRestingPriceNotTheIncomingOne() {
            limit(1, ALICE, SELL, 100, 10);

            List<Event> events = limit(2, BOB, BUY, 105, 10);

            assertEquals(List.of(
                    accepted(2, BOB, BUY, 105, 10),
                    trade(1, 100, 10, 1, ALICE, 2, BOB, BUY, 0, 0)), events);
            assertEquals(0, engine.book().orderCount());
        }

        @Test
        void partialFillLeavesTheRemainderResting() {
            limit(1, ALICE, SELL, 100, 4);

            List<Event> events = limit(2, BOB, BUY, 100, 10);

            assertEquals(trade(1, 100, 4, 1, ALICE, 2, BOB, BUY, 0, 6), events.get(1));
            assertEquals(2, events.size(), "no cancel: the remainder rests");
            assertEquals(100, engine.book().bestBid());
            assertEquals(6, engine.book().remaining(2));
            assertEquals(OrderBook.NO_PRICE, engine.book().bestAsk());
        }

        @Test
        void partialFillOfTheRestingOrderKeepsItsPlace() {
            limit(1, ALICE, SELL, 100, 10);
            limit(2, CAROL, SELL, 100, 10);

            limit(3, BOB, BUY, 100, 4);
            List<Event> events = limit(4, DAVE, BUY, 100, 3);

            assertEquals(trade(2, 100, 3, 1, ALICE, 4, DAVE, BUY, 3, 0), events.get(1),
                    "Alice is still first in the queue after her partial fill");
        }

        @Test
        void sweepsSeveralLevelsBestPriceFirst() {
            limit(1, ALICE, SELL, 102, 5);
            limit(2, CAROL, SELL, 100, 5);
            limit(3, DAVE, SELL, 101, 5);

            List<Event> events = limit(4, BOB, BUY, 102, 12);

            assertEquals(List.of(
                    accepted(4, BOB, BUY, 102, 12),
                    trade(1, 100, 5, 2, CAROL, 4, BOB, BUY, 0, 7),
                    trade(2, 101, 5, 3, DAVE, 4, BOB, BUY, 0, 2),
                    trade(3, 102, 2, 1, ALICE, 4, BOB, BUY, 3, 0)), events);
            assertEquals(102, engine.book().bestAsk());
            assertEquals(3, engine.book().remaining(1));
        }

        @Test
        void stopsAtTheLimitPrice() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, CAROL, SELL, 103, 5);

            List<Event> events = limit(3, BOB, BUY, 101, 8);

            assertEquals(2, events.size());
            assertEquals(3, engine.book().remaining(3), "3 left over rest at 101");
            assertEquals(101, engine.book().bestBid());
            assertEquals(103, engine.book().bestAsk());
        }

        @Test
        void sellSideMirrorsBuySide() {
            limit(1, ALICE, BUY, 99, 5);
            limit(2, CAROL, BUY, 101, 5);

            List<Event> events = limit(3, BOB, SELL, 99, 7);

            assertEquals(List.of(
                    new Accepted(seq, 3, BOB, SELL, OrderType.LIMIT, TimeInForce.GTC, 99, 7),
                    trade(1, 101, 5, 2, CAROL, 3, BOB, SELL, 0, 2),
                    trade(2, 99, 2, 1, ALICE, 3, BOB, SELL, 3, 0)), events);
        }
    }

    @Nested
    @DisplayName("Time priority")
    class TimePriority {

        @Test
        void oldestOrderAtAPriceFillsFirst() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, CAROL, SELL, 100, 5);
            limit(3, DAVE, SELL, 100, 5);

            List<Trade> trades = limit(4, BOB, BUY, 100, 12).stream()
                    .filter(Trade.class::isInstance).map(Trade.class::cast).toList();

            assertEquals(List.of(1L, 2L, 3L), trades.stream().map(Trade::makerOrderId).toList());
            assertEquals(List.of(5L, 5L, 2L), trades.stream().map(Trade::qty).toList());
        }

        @Test
        void cancellingFromTheMiddleKeepsTheRestInOrder() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, CAROL, SELL, 100, 5);
            limit(3, DAVE, SELL, 100, 5);
            send(new CancelOrder(2, CAROL));

            List<Trade> trades = limit(4, BOB, BUY, 100, 10).stream()
                    .filter(Trade.class::isInstance).map(Trade.class::cast).toList();

            assertEquals(List.of(1L, 3L), trades.stream().map(Trade::makerOrderId).toList());
        }
    }

    @Nested
    @DisplayName("Market, IOC and FOK")
    class TimeInForceRules {

        @Test
        void marketOrderSweepsAtAnyPrice() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, CAROL, SELL, 250, 5);

            List<Event> events = market(3, BOB, BUY, 8);

            assertEquals(List.of(
                    new Accepted(seq, 3, BOB, BUY, OrderType.MARKET, TimeInForce.IOC, 0, 8),
                    trade(1, 100, 5, 1, ALICE, 3, BOB, BUY, 0, 3),
                    trade(2, 250, 3, 2, CAROL, 3, BOB, BUY, 2, 0)), events);
        }

        @Test
        void marketRemainderIsCancelledNeverRests() {
            limit(1, ALICE, SELL, 100, 5);

            List<Event> events = market(2, BOB, BUY, 8);

            assertEquals(new Cancelled(seq, 2, 3, CancelReason.MARKET_REMAINDER), events.getLast());
            assertEquals(OrderBook.NO_PRICE, engine.book().bestBid());
        }

        @Test
        void marketOrderIntoAnEmptyBookIsCancelled() {
            List<Event> events = market(1, BOB, SELL, 8);

            assertEquals(List.of(
                    new Accepted(seq, 1, BOB, SELL, OrderType.MARKET, TimeInForce.IOC, 0, 8),
                    new Cancelled(seq, 1, 8, CancelReason.MARKET_REMAINDER)), events);
        }

        @Test
        void iocFillsWhatItCanAndCancelsTheRest() {
            limit(1, ALICE, SELL, 100, 5);

            List<Event> events = order(2, BOB, BUY, OrderType.LIMIT, TimeInForce.IOC, 100, 8);

            assertEquals(trade(1, 100, 5, 1, ALICE, 2, BOB, BUY, 0, 3), events.get(1));
            assertEquals(new Cancelled(seq, 2, 3, CancelReason.IOC_REMAINDER), events.get(2));
            assertEquals(0, engine.book().orderCount());
        }

        @Test
        void fokWithoutEnoughLiquidityTradesNothing() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, CAROL, SELL, 101, 2);

            List<Event> events = order(3, BOB, BUY, OrderType.LIMIT, TimeInForce.FOK, 101, 8);

            assertEquals(List.of(
                    new Accepted(seq, 3, BOB, BUY, OrderType.LIMIT, TimeInForce.FOK, 101, 8),
                    new Cancelled(seq, 3, 8, CancelReason.FOK_UNFILLED)), events);
            assertEquals(5, engine.book().remaining(1), "book untouched");
            assertEquals(2, engine.book().remaining(2));
        }

        @Test
        void fokWithEnoughLiquidityFillsCompletely() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, CAROL, SELL, 101, 5);

            List<Event> events = order(3, BOB, BUY, OrderType.LIMIT, TimeInForce.FOK, 101, 8);

            assertEquals(3, events.size());
            assertEquals(0, ((Trade) events.getLast()).takerRemaining());
        }

        @Test
        void fokDoesNotCountTheAccountsOwnOrdersAsLiquidity() {
            limit(1, BOB, SELL, 100, 10);
            limit(2, ALICE, SELL, 100, 3);

            List<Event> events = order(3, BOB, BUY, OrderType.LIMIT, TimeInForce.FOK, 100, 5);

            assertEquals(new Cancelled(seq, 3, 5, CancelReason.FOK_UNFILLED), events.getLast());
            assertEquals(10, engine.book().remaining(1), "nothing cancelled when FOK fails");
        }

        @Test
        void marketGtcIsRejected() {
            List<Event> events = order(1, BOB, BUY, OrderType.MARKET, TimeInForce.GTC, 0, 5);

            assertEquals(List.of(new Rejected(seq, 1, RejectReason.INVALID_TIME_IN_FORCE)), events);
        }
    }

    @Nested
    @DisplayName("Self-trade prevention")
    class SelfTrade {

        @Test
        void cancelsTheRestingOrderAndKeepsMatching() {
            limit(1, BOB, SELL, 100, 5);
            limit(2, ALICE, SELL, 100, 5);

            List<Event> events = limit(3, BOB, BUY, 100, 5);

            assertEquals(List.of(
                    accepted(3, BOB, BUY, 100, 5),
                    new Cancelled(seq, 1, 5, CancelReason.SELF_TRADE),
                    trade(1, 100, 5, 2, ALICE, 3, BOB, BUY, 0, 0)), events);
            assertEquals(0, engine.book().orderCount());
        }

        @Test
        void neverProducesATradeWithTheSameAccountOnBothSides() {
            limit(1, BOB, SELL, 100, 5);

            List<Event> events = market(2, BOB, BUY, 5);

            assertTrue(events.stream().noneMatch(Trade.class::isInstance));
            assertEquals(new Cancelled(seq, 2, 5, CancelReason.MARKET_REMAINDER), events.getLast());
        }
    }

    @Nested
    @DisplayName("Cancels")
    class Cancels {

        @Test
        void cancelRemovesTheOrderAndReportsWhatWasLeft() {
            limit(1, ALICE, BUY, 100, 10);
            limit(2, BOB, SELL, 100, 4);

            List<Event> events = send(new CancelOrder(1, ALICE));

            assertEquals(List.of(new Cancelled(seq, 1, 6, CancelReason.USER)), events);
            assertEquals(OrderBook.NO_PRICE, engine.book().bestBid());
        }

        @Test
        void cancelOfAnUnknownOrderIsRejected() {
            assertEquals(List.of(new CancelRejected(seq + 1, 42, RejectReason.UNKNOWN_ORDER)),
                    send(new CancelOrder(42, ALICE)));
        }

        @Test
        void cancelOfAFilledOrderIsRejected() {
            limit(1, ALICE, SELL, 100, 5);
            limit(2, BOB, BUY, 100, 5);

            assertEquals(List.of(new CancelRejected(seq + 1, 1, RejectReason.UNKNOWN_ORDER)),
                    send(new CancelOrder(1, ALICE)));
        }

        @Test
        void onlyTheOwnerCanCancel() {
            limit(1, ALICE, BUY, 100, 10);

            assertEquals(List.of(new CancelRejected(seq + 1, 1, RejectReason.NOT_OWNER)),
                    send(new CancelOrder(1, BOB)));
            assertEquals(10, engine.book().remaining(1));
        }
    }

    @Nested
    @DisplayName("Validation")
    class Validation {

        @Test
        void rejectsZeroOrNegativeQuantity() {
            assertEquals(List.of(new Rejected(seq + 1, 1, RejectReason.INVALID_QUANTITY)), limit(1, ALICE, BUY, 100, 0));
            assertEquals(List.of(new Rejected(seq + 1, 2, RejectReason.INVALID_QUANTITY)), limit(2, ALICE, BUY, 100, -5));
        }

        @Test
        void rejectsLimitWithoutAPositivePrice() {
            assertEquals(List.of(new Rejected(seq + 1, 1, RejectReason.INVALID_PRICE)), limit(1, ALICE, BUY, 0, 5));
        }

        @Test
        void rejectsAnIdThatIsAlreadyLive() {
            limit(1, ALICE, BUY, 100, 5);

            assertEquals(List.of(new Rejected(seq + 1, 1, RejectReason.DUPLICATE_ORDER_ID)),
                    limit(1, BOB, SELL, 200, 5));
            assertEquals(1, engine.book().orderCount());
        }

        @Test
        void rejectedOrdersDoNotTouchTheBook() {
            limit(1, ALICE, SELL, 100, 5);
            long before = engine.book().stateHash();

            limit(2, BOB, BUY, 100, 0);

            assertEquals(before, engine.book().stateHash());
        }
    }

    @Nested
    @DisplayName("Sequencing")
    class Sequencing {

        @Test
        void aCommandWithAnOldSequenceNumberIsIgnored() {
            engine.process(10, NewOrder.limit(1, ALICE, SELL, 100, 5));
            sink.events.clear();

            assertFalse(engine.process(10, NewOrder.limit(2, BOB, BUY, 100, 5)), "same seq");
            assertFalse(engine.process(7, NewOrder.limit(3, BOB, BUY, 100, 5)), "older seq");

            assertTrue(sink.events.isEmpty());
            assertEquals(2, engine.duplicatesIgnored());
            assertEquals(5, engine.book().remaining(1));
        }

        @Test
        void gapsInSequenceNumbersAreAllowed() {
            assertTrue(engine.process(10, NewOrder.limit(1, ALICE, SELL, 100, 5)));
            assertTrue(engine.process(15, NewOrder.limit(2, BOB, BUY, 100, 5)));
            assertEquals(15, engine.lastSeq());
        }

        @Test
        void everyEventCarriesTheSequenceOfItsCommand() {
            engine.process(41, NewOrder.limit(1, ALICE, SELL, 100, 5));
            engine.process(42, NewOrder.limit(2, BOB, BUY, 100, 5));

            assertEquals(List.of(41L, 42L, 42L), sink.events.stream().map(Event::seq).toList());
        }
    }

    @Nested
    @DisplayName("Depth")
    class Depth {

        @Test
        void aggregatesQuantityPerLevelBestFirst() {
            limit(1, ALICE, BUY, 100, 5);
            limit(2, CAROL, BUY, 100, 7);
            limit(3, DAVE, BUY, 99, 3);
            limit(4, ALICE, BUY, 98, 1);

            long[] prices = new long[2];
            long[] qty = new long[2];
            int n = engine.book().depth(BUY, prices, qty);

            assertEquals(2, n);
            assertEquals(100, prices[0]);
            assertEquals(12, qty[0]);
            assertEquals(99, prices[1]);
            assertEquals(3, qty[1]);
        }
    }
}
