package dev.bullvane.marketdata;

import java.util.concurrent.CompletableFuture;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The same data as the WebSocket snapshots, for initial page loads and clients that don't stream. */
@RestController
@CrossOrigin
class MdRestController {

    private final MarketDataHub hub;

    MdRestController(MarketDataHub hub) {
        this.hub = hub;
    }

    @GetMapping("/v1/md/tickers")
    CompletableFuture<ResponseEntity<String>> tickers() {
        return hub.query(h -> ok(h.write(Messages.tickersSnapshot(h.allSymbols()))));
    }

    @GetMapping("/v1/md/book/{symbol}")
    CompletableFuture<ResponseEntity<String>> book(@PathVariable String symbol) {
        return hub.query(h -> {
            SymbolState s = h.symbol(symbol.toUpperCase());
            return s == null ? notFound() : ok(h.write(Messages.bookSnapshot(s)));
        });
    }

    @GetMapping("/v1/md/trades/{symbol}")
    CompletableFuture<ResponseEntity<String>> trades(@PathVariable String symbol) {
        return hub.query(h -> {
            SymbolState s = h.symbol(symbol.toUpperCase());
            return s == null ? notFound() : ok(h.write(Messages.tradesSnapshot(s)));
        });
    }

    @GetMapping("/v1/md/candles/{symbol}")
    CompletableFuture<ResponseEntity<String>> candles(@PathVariable String symbol, @RequestParam(defaultValue = "1m") String interval) {
        return hub.query(h -> {
            SymbolState s = h.symbol(symbol.toUpperCase());
            if (s == null || !SymbolState.INTERVALS.containsKey(interval)) {
                return notFound();
            }
            return ok(h.write(Messages.candlesSnapshot(s, interval)));
        });
    }

    private static ResponseEntity<String> ok(String body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity<String> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"No market data for that symbol or interval\"}}");
    }
}
