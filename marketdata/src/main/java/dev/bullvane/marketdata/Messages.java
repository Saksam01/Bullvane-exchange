package dev.bullvane.marketdata;

import dev.bullvane.engine.Side;
import dev.bullvane.protocol.Level;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The JSON messages sent to clients. Prices are decimal strings, quantities integers, times epoch ms.
 *
 * <pre>
 * book.snapshot  {symbol, seq, bids:[[price, qty]...], asks:[...]}     best first, up to 20 levels a side
 * book.delta     {symbol, seq, changes:[["B"|"S", price, qty]...]}     qty 0 removes the level; seq = previous + 1
 * trades.snapshot{symbol, trades:[trade...]}  newest first
 * trade          {symbol, id, price, qty, side, time}                  side is the taker's (aggressor's)
 * candles.snapshot{symbol, interval, candles:[[time, o, h, l, c, volume]...]}
 * candle         {symbol, interval, candle:[time, o, h, l, c, volume]} the candle in progress, or a new one
 * tickers.snapshot{tickers:[ticker...]},  ticker {symbol, last, open, high, low, volume, trades}
 * </pre>
 */
final class Messages {

    private Messages() {
    }

    static Map<String, Object> bookSnapshot(SymbolState s) {
        Map<String, Object> m = typed("book.snapshot");
        m.put("symbol", s.symbol);
        m.put("seq", s.bookSeq);
        m.put("bids", levels(s.bids));
        m.put("asks", levels(s.asks));
        return m;
    }

    static Map<String, Object> bookDelta(String symbol, long seq, List<Level> changes) {
        Map<String, Object> m = typed("book.delta");
        m.put("symbol", symbol);
        m.put("seq", seq);
        List<List<Object>> c = new ArrayList<>(changes.size());
        for (Level l : changes) {
            c.add(List.of(l.side() == Side.BUY ? "B" : "S", Prices.rupees(l.price()), l.qty()));
        }
        m.put("changes", c);
        return m;
    }

    static Map<String, Object> tradesSnapshot(SymbolState s) {
        Map<String, Object> m = typed("trades.snapshot");
        m.put("symbol", s.symbol);
        m.put("trades", s.recentTrades().stream().map(t -> tradeBody(s.symbol, t)).toList());
        return m;
    }

    static Map<String, Object> trade(String symbol, SymbolState.Trade t) {
        Map<String, Object> m = typed("trade");
        m.putAll(tradeBody(symbol, t));
        return m;
    }

    static Map<String, Object> candlesSnapshot(SymbolState s, String interval) {
        Map<String, Object> m = typed("candles.snapshot");
        m.put("symbol", s.symbol);
        m.put("interval", interval);
        m.put("candles", s.candles.get(interval).all().stream().map(Messages::candleBody).toList());
        return m;
    }

    static Map<String, Object> candle(String symbol, String interval, CandleSeries.Candle c) {
        Map<String, Object> m = typed("candle");
        m.put("symbol", symbol);
        m.put("interval", interval);
        m.put("candle", candleBody(c));
        return m;
    }

    static Map<String, Object> tickersSnapshot(Iterable<SymbolState> all) {
        Map<String, Object> m = typed("tickers.snapshot");
        List<Map<String, Object>> list = new ArrayList<>();
        all.forEach(s -> list.add(tickerBody(s.ticker())));
        m.put("tickers", list);
        return m;
    }

    static Map<String, Object> ticker(SymbolState.Ticker t) {
        Map<String, Object> m = typed("ticker");
        m.putAll(tickerBody(t));
        return m;
    }

    static Map<String, Object> info(String type, String key, Object value) {
        Map<String, Object> m = typed(type);
        m.put(key, value);
        return m;
    }

    private static Map<String, Object> tradeBody(String symbol, SymbolState.Trade t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", symbol);
        m.put("id", t.id());
        m.put("price", Prices.rupees(t.price()));
        m.put("qty", t.qty());
        m.put("side", t.takerSide() == Side.BUY ? "BUY" : "SELL");
        m.put("time", t.time());
        return m;
    }

    private static Map<String, Object> tickerBody(SymbolState.Ticker t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", t.symbol());
        m.put("last", t.last() == null ? null : Prices.rupees(t.last()));
        m.put("open", t.open() == null ? null : Prices.rupees(t.open()));
        m.put("high", t.high() == null ? null : Prices.rupees(t.high()));
        m.put("low", t.low() == null ? null : Prices.rupees(t.low()));
        m.put("volume", t.volume());
        m.put("status", t.status());
        m.put("haltReason", t.haltReason());
        m.put("trades", t.trades());
        return m;
    }

    private static List<Object> candleBody(CandleSeries.Candle c) {
        return List.of(c.time(), Prices.rupees(c.open()), Prices.rupees(c.high()), Prices.rupees(c.low()),
                Prices.rupees(c.close()), c.volume());
    }

    private static List<List<Object>> levels(TreeMap<Long, Long> side) {
        List<List<Object>> out = new ArrayList<>(side.size());
        side.forEach((price, qty) -> out.add(List.of(Prices.rupees(price), qty)));
        return out;
    }

    private static Map<String, Object> typed(String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        return m;
    }
}
