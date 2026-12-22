package dev.bullvane.marketdata;

import dev.bullvane.engine.Side;
import dev.bullvane.protocol.EngineEvent;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Level;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Everything market data knows about one symbol, rebuilt purely from the event log. Owned by the hub thread.
 *
 * <p>The book is a copy of the engine's top levels: the engine publishes exactly which levels changed with each
 * command, so applying the changes in order keeps this copy identical. {@link #bookSeq} counts book updates for
 * this symbol, so a subscriber can tell if it missed one.
 */
final class SymbolState {

    static final Map<String, Long> INTERVALS = new LinkedHashMap<>();

    static {
        INTERVALS.put("5s", 5_000L);
        INTERVALS.put("1m", 60_000L);
        INTERVALS.put("5m", 300_000L);
    }

    record Trade(long id, long price, long qty, Side takerSide, long time) {
    }

    /** {@code status} is TRADING or HALTED; {@code haltReason} PRICE_BAND or MANUAL while halted. */
    record Ticker(String symbol, Long last, Long open, Long high, Long low, long volume, long trades,
                  String status, String haltReason) {
    }

    /** What changed after one events message. Empty lists mean nothing to publish. */
    record Update(List<Level> book, long bookSeq, List<Trade> trades, Map<String, CandleSeries.Candle> candles, boolean statusChanged) {
        boolean isEmpty() {
            return book.isEmpty() && trades.isEmpty();
        }
    }

    final String symbol;
    final TreeMap<Long, Long> bids = new TreeMap<>(Comparator.reverseOrder());
    final TreeMap<Long, Long> asks = new TreeMap<>();
    final Map<String, CandleSeries> candles = new LinkedHashMap<>();
    private final ArrayDeque<Trade> recentTrades = new ArrayDeque<>();
    long bookSeq;
    long engineSeq;
    private Long last;
    private Long open;
    private Long high;
    private Long low;
    private long volume;
    private long tradeCount;

    SymbolState(String symbol) {
        this.symbol = symbol;
        INTERVALS.forEach((name, ms) -> candles.put(name, new CandleSeries(ms, 720)));
    }

    private String status = "TRADING";
    private String haltReason;

    Update apply(EventsMessage m, long timeMs) {
        engineSeq = m.seq();
        for (Level l : m.book()) {
            TreeMap<Long, Long> side = l.side() == Side.BUY ? bids : asks;
            if (l.qty() == 0) {
                side.remove(l.price());
            } else {
                side.put(l.price(), l.qty());
            }
        }
        if (!m.book().isEmpty()) {
            bookSeq++;
        }
        boolean statusChanged = false;
        List<Trade> trades = new ArrayList<>(2);
        Map<String, CandleSeries.Candle> touched = new LinkedHashMap<>();
        for (EngineEvent e : m.events()) {
            if (e instanceof EngineEvent.Halted h) {
                status = "HALTED";
                haltReason = h.reason().name();
                statusChanged = true;
            } else if (e instanceof EngineEvent.Resumed) {
                status = "TRADING";
                haltReason = null;
                statusChanged = true;
            } else if (e instanceof EngineEvent.Trade t) {
                Trade trade = new Trade(t.tradeId(), t.price(), t.qty(), t.takerSide(), timeMs);
                trades.add(trade);
                recentTrades.addFirst(trade);
                if (recentTrades.size() > 100) {
                    recentTrades.removeLast();
                }
                if (open == null) {
                    open = t.price();
                    high = t.price();
                    low = t.price();
                }
                last = t.price();
                high = Math.max(high, t.price());
                low = Math.min(low, t.price());
                volume += t.qty();
                tradeCount++;
                candles.forEach((name, series) -> touched.put(name, series.onTrade(timeMs, t.price(), t.qty())));
            }
        }
        return new Update(m.book(), bookSeq, trades, touched, statusChanged);
    }

    List<Trade> recentTrades() {
        return new ArrayList<>(recentTrades);
    }

    Ticker ticker() {
        return new Ticker(symbol, last, open, high, low, volume, tradeCount, status, haltReason);
    }
}
