package dev.bullvane.bots;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class StrategyTest {

    private final SplittableRandom rnd = new SplittableRandom(7);

    @Test
    void marketMakerQuotesBothSidesWithoutCrossingAndReplacesItsOldQuotes() {
        FakeExchange ex = new FakeExchange();
        FakeMarket m = new FakeMarket("INFY");
        MarketMaker mm = new MarketMaker("mm", 20_000);

        mm.step(ex, m, rnd);
        assertEquals(2 * MarketMaker.LEVELS, ex.open.size());
        long bestBid = ex.open.values().stream().filter(o -> o.side().equals("BUY")).mapToLong(Exchange.OpenOrder::priceTicks).max().orElseThrow();
        long bestAsk = ex.open.values().stream().filter(o -> o.side().equals("SELL")).mapToLong(Exchange.OpenOrder::priceTicks).min().orElseThrow();
        assertTrue(bestBid < 10_000 && 10_000 < bestAsk, "quotes straddle fair value: " + bestBid + " / " + bestAsk);

        m.fair.put("INFY", 10_100.0);
        mm.step(ex, m, rnd);
        assertEquals(2 * MarketMaker.LEVELS, ex.cancelled.size(), "old quotes cancelled before requoting");
        assertEquals(2 * MarketMaker.LEVELS, ex.open.size(), "never more than one ladder resting");
        assertTrue(ex.open.values().stream().allMatch(o -> Math.abs(o.priceTicks() - 10_100) <= 5), "requoted around the new fair value");
    }

    @Test
    void marketMakerLeansAgainstItsInventory() {
        assertEquals(0, MarketMaker.skew(20_000, 20_000));
        assertTrue(MarketMaker.skew(22_000, 20_000) < 0, "long: quote lower to sell");
        assertTrue(MarketMaker.skew(18_000, 20_000) > 0, "short: quote higher to buy");
        assertEquals(-MarketMaker.MAX_SKEW_TICKS, MarketMaker.skew(1_000_000, 20_000), "capped");
        assertEquals(MarketMaker.MAX_SKEW_TICKS, MarketMaker.skew(0, 20_000), "capped");
    }

    @Test
    void noiseTraderMixesOrderTypesAndKeepsItsRestingOrdersBounded() {
        FakeExchange ex = new FakeExchange();
        FakeMarket m = new FakeMarket("INFY");
        m.quote("INFY", 9_998, 10_002);
        NoiseTrader n = new NoiseTrader("noise");
        for (int i = 0; i < 5_000; i++) {
            n.step(ex, m, rnd);
            assertTrue(ex.open.size() <= NoiseTrader.MAX_OPEN_PER_SYMBOL, "resting orders stay bounded, had " + ex.open.size());
        }
        assertTrue(ex.placed.stream().anyMatch(o -> o.type().equals("MARKET")));
        assertTrue(ex.placed.stream().anyMatch(o -> o.tif().equals("IOC") && o.type().equals("LIMIT")));
        assertTrue(ex.placed.stream().anyMatch(o -> o.tif().equals("GTC")));
        long buys = ex.placed.stream().filter(o -> o.side().equals("BUY")).count();
        assertTrue(Math.abs(buys - ex.placed.size() / 2.0) < ex.placed.size() * 0.1, "roughly balanced sides");
        assertTrue(ex.placed.stream().filter(o -> o.type().equals("LIMIT")).allMatch(o -> Math.abs(o.priceTicks() - 10_000) <= 4));
    }

    @Test
    void momentumTraderFollowsTheTrendAndStaysWithinItsPositionLimit() {
        FakeExchange ex = new FakeExchange();
        FakeMarket m = new FakeMarket("TCS");
        MomentumTrader t = new MomentumTrader("mom", 20_000);

        for (int i = 0; i < MomentumTrader.WINDOW; i++) {        // flat: nothing to do
            m.quote("TCS", 9_999, 10_001);
            t.step(ex, m, rnd);
        }
        assertEquals(0, ex.placed.size());

        long px = 10_000;
        for (int i = 0; i < 400; i++) {                           // a long rally
            px += 10;
            m.quote("TCS", px - 1, px + 1);
            t.step(ex, m, rnd);
        }
        assertTrue(ex.placed.stream().allMatch(o -> o.side().equals("BUY") && o.tif().equals("IOC")), "only buys in a rally");
        long bought = ex.placed.stream().mapToLong(Exchange.Order::qty).sum();
        assertTrue(bought > 0 && bought <= MomentumTrader.MAX_POSITION, "bought " + bought + ", capped at the limit");

        ex.placed.clear();
        for (int i = 0; i < 100; i++) {                           // then a slide
            px -= 15;
            m.quote("TCS", px - 1, px + 1);
            t.step(ex, m, rnd);
        }
        assertTrue(!ex.placed.isEmpty() && ex.placed.stream().allMatch(o -> o.side().equals("SELL")), "sells in a slide");
    }

    @Test
    void tradingResultIgnoresPriceMovesOnSharesHeldAllAlong() {
        FakeMarket m = new FakeMarket("INFY");
        java.util.Map<String, Long> start = java.util.Map.of("INR", 1_000_000_00L, "INFY", 20_000L);
        m.quote("INFY", 10_999, 11_001);                          // price up 10%: holding gained, trading did not
        assertEquals(0, BotRunner.tradingPnl(start, start, m));
        // Bought 100 at Rs 500.00 (10,000 ticks), now marked at Rs 550.00: + Rs 5,000.
        java.util.Map<String, Long> now = java.util.Map.of("INR", 1_000_000_00L - 100 * 500_00L, "INFY", 20_100L);
        assertEquals(5_000_00L, BotRunner.tradingPnl(start, now, m));
    }

    @Test
    void botsLeaveAHaltedSymbolAlone() {
        FakeExchange ex = new FakeExchange();
        FakeMarket m = new FakeMarket("INFY", "TCS");
        m.halted.add("TCS");
        MarketMaker mm = new MarketMaker("mm", 20_000);
        NoiseTrader noise = new NoiseTrader("noise");
        for (int i = 0; i < 500; i++) {
            mm.step(ex, m, rnd);
            noise.step(ex, m, rnd);
        }
        assertTrue(ex.placed.stream().noneMatch(o -> o.symbol().equals("TCS")), "no orders into a halt");
        assertTrue(ex.placed.stream().anyMatch(o -> o.symbol().equals("INFY")), "still trading the rest");
    }

    @Test
    void botsPullTheirOrdersWhenASymbolHalts() {
        FakeExchange ex = new FakeExchange();
        FakeMarket m = new FakeMarket("INFY", "TCS");
        MarketMaker mm = new MarketMaker("mm", 20_000);
        NoiseTrader noise = new NoiseTrader("noise");
        for (int i = 0; i < 200; i++) {
            mm.step(ex, m, rnd);
            noise.step(ex, m, rnd);
        }
        assertTrue(ex.openOrders("TCS").size() > 0, "resting orders in TCS before the halt");
        m.halted.add("TCS");
        for (int i = 0; i < 4; i++) {                  // the maker visits each symbol every other step
            mm.step(ex, m, rnd);
            noise.step(ex, m, rnd);
        }
        assertEquals(List.of(), ex.openOrders("TCS"), "nothing left resting in a halted symbol");
    }
}
