package dev.bullvane.bots;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Prices for the bots: fair values that drift on their own, and the real top of book and last trade polled
 * from the market data service's REST API. If market data is unreachable, bots fall back to fair value.
 */
final class MarketView implements Market {

    private static final Logger log = LoggerFactory.getLogger(MarketView.class);
    private static final double STEP_SIGMA = 0.0006;              // per 250 ms: about 1% a minute
    private static final double JUMP_CHANCE = 0.002;              // per 250 ms: a "news" move every couple of minutes

    private final HttpClient http;
    private final JsonMapper json;
    private final String omsUrl;
    private final String mdUrl;
    private final SplittableRandom rnd = new SplittableRandom();
    private final Map<String, Double> fair = new ConcurrentHashMap<>();
    /** Until when (epoch ms) a shocked symbol's fair value is not pulled back toward the last trade. */
    private final Map<String, Long> shockedUntil = new ConcurrentHashMap<>();
    static final long SHOCK_MILLIS = 30_000;
    private final Map<String, long[]> top = new ConcurrentHashMap<>();      // {bid, ask, last}
    private volatile List<String> symbols = List.of();
    private final java.util.Set<String> halted = ConcurrentHashMap.newKeySet();
    private volatile boolean running;

    MarketView(HttpClient http, JsonMapper json, String omsUrl, String mdUrl) {
        this.http = http;
        this.json = json;
        this.omsUrl = omsUrl;
        this.mdUrl = mdUrl;
    }

    /** Loads the listed symbols and their reference prices, waiting for the order service to come up. */
    void start() throws InterruptedException {
        while (symbols.isEmpty()) {
            try {
                List<String> list = new ArrayList<>();
                for (JsonNode s : get(omsUrl + "/v1/symbols")) {
                    String sym = s.get("symbol").asString();
                    long last = s.path("lastPrice").isString() ? OmsClient.ticks(s.get("lastPrice").asString()) : 0;
                    long ref = OmsClient.ticks(s.get("refPrice").asString());
                    fair.put(sym, (double) (last > 0 ? last : ref));     // never trust a zero price
                    list.add(sym);
                }
                symbols = List.copyOf(list);
            } catch (RuntimeException e) {
                log.info("Waiting for the order service at {} ...", omsUrl);
                Thread.sleep(2_000);
            }
        }
        running = true;
        Thread.ofVirtual().name("fair-values").start(this::walk);
        Thread.ofVirtual().name("md-poll").start(this::poll);
    }

    void stop() {
        running = false;
    }

    private void walk() {
        while (running) {
            for (String s : symbols) {
                double f = fair.get(s);
                double move = STEP_SIGMA * rnd.nextGaussian();
                if (rnd.nextDouble() < JUMP_CHANCE) {
                    move += (rnd.nextBoolean() ? 1 : -1) * (0.005 + rnd.nextDouble() * 0.01);
                }
                long last = top.getOrDefault(s, new long[3])[2];
                boolean shocked = System.currentTimeMillis() < shockedUntil.getOrDefault(s, 0L);
                // Stays near where the market actually trades, except just after news: then the market has to
                // come to the new price, not the price back to the market.
                double pull = last > 0 && !shocked ? (last - f) / f * 0.02 : 0;
                fair.put(s, Math.max(20, f * Math.exp(move + pull)));
            }
            sleep(250);
        }
    }

    private void poll() {
        while (running) {
            for (String s : symbols) {
                try {
                    JsonNode b = get(mdUrl + "/v1/md/book/" + s);
                    long bid = b.at("/bids/0/0").isMissingNode() ? 0 : OmsClient.ticks(b.at("/bids/0/0").asString());
                    long ask = b.at("/asks/0/0").isMissingNode() ? 0 : OmsClient.ticks(b.at("/asks/0/0").asString());
                    top.merge(s, new long[]{bid, ask, 0}, (old, n) -> new long[]{n[0], n[1], old[2]});
                } catch (RuntimeException e) {
                    // no market data yet for this symbol, or the service is down: keep the last view
                }
            }
            try {
                for (JsonNode t : get(mdUrl + "/v1/md/tickers").get("tickers")) {
                    if ("HALTED".equals(t.path("status").asString(""))) {
                        halted.add(t.get("symbol").asString());
                    } else {
                        halted.remove(t.get("symbol").asString());
                    }
                    if (t.path("last").isString()) {
                        long last = OmsClient.ticks(t.get("last").asString());
                        if (last <= 0) {
                            continue;
                        }
                        top.merge(t.get("symbol").asString(), new long[]{0, 0, last}, (old, n) -> new long[]{old[0], old[1], n[2]});
                    }
                }
            } catch (RuntimeException e) {
                // keep the last view
            }
            sleep(500);
        }
    }

    private JsonNode get(String url) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + r.statusCode());
            }
            return json.readTree(r.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public List<String> symbols() {
        return symbols;
    }

    @Override
    public boolean halted(String symbol) {
        return halted.contains(symbol);
    }

    /** Demo: news hits one symbol. Its fair value jumps by {@code percent}, and the bots chase it. */
    void shock(String symbol, double percent) {
        fair.computeIfPresent(symbol, (s, f) -> f * (1 + percent / 100));
        shockedUntil.put(symbol, System.currentTimeMillis() + SHOCK_MILLIS);
    }

    @Override
    public double fair(String symbol) {
        return fair.getOrDefault(symbol, 0.0);
    }

    @Override
    public long bestBid(String symbol) {
        return top.getOrDefault(symbol, new long[3])[0];
    }

    @Override
    public long bestAsk(String symbol) {
        return top.getOrDefault(symbol, new long[3])[1];
    }

    @Override
    public long last(String symbol) {
        return top.getOrDefault(symbol, new long[3])[2];
    }

}
