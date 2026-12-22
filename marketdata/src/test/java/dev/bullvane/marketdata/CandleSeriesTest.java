package dev.bullvane.marketdata;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class CandleSeriesTest {

    @Test
    void tradesInOneIntervalFormOneCandle() {
        CandleSeries s = new CandleSeries(60_000, 10);
        s.onTrade(120_500, 100, 5);
        s.onTrade(150_000, 104, 2);
        s.onTrade(170_000, 98, 1);
        CandleSeries.Candle c = s.onTrade(179_999, 101, 4);

        assertEquals(new CandleSeries.Candle(120_000, 100, 104, 98, 101, 12), c);
        assertEquals(1, s.all().size());
    }

    @Test
    void aNewIntervalStartsANewCandleAndOldOnesRollOff() {
        CandleSeries s = new CandleSeries(1_000, 3);
        for (int i = 0; i < 5; i++) {
            s.onTrade(i * 1_000L + 10, 100 + i, 1);
        }
        List<CandleSeries.Candle> all = s.all();
        assertEquals(3, all.size());
        assertEquals(2_000, all.getFirst().time());
        assertEquals(104, all.getLast().close());
    }
}
