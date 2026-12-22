package dev.bullvane.bots;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Runs every configured bot on its own virtual thread at the current {@link Level}. */
@Component
public class BotRunner {

    private static final Logger log = LoggerFactory.getLogger(BotRunner.class);
    static final String DOMAIN = "@bots.bullvane.dev";
    static final long STARTING_SHARES = 20_000;              // what the order service seeds each bot with

    public record BotStatus(String name, String kind, long orders, long accepted, long cancels, long errors,
                            Map<String, Long> rejects, Double avgPlaceMs, String pnl, String lastError) {
    }

    public record Status(Level level, int bots, long orders, long accepted, long cancels, List<BotStatus> detail) {
    }

    private record Running(Bot bot, Exchange exchange, OmsClient client, BotStats stats) {
    }

    private final BotProperties props;
    private final JsonMapper json;
    private final MeterRegistry metrics;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final List<Running> bots = new ArrayList<>();
    private volatile Level level;
    private volatile boolean running;
    private MarketView market;

    BotRunner(BotProperties props, JsonMapper json, MeterRegistry metrics) {
        this.props = props;
        this.json = json;
        this.metrics = metrics;
        this.level = props.level() == null ? Level.CALM : props.level();
        Gauge.builder("bot.level", this, r -> r.level.speed).description("0 off, 1 calm, 4 busy, 16 stress").register(metrics);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        Thread.ofVirtual().name("bots-start").start(() -> {
            try {
                market = new MarketView(http, json, props.omsUrl(), props.mdUrl());
                market.start();
                props.marketMakers().forEach(n -> add(new MarketMaker(n, STARTING_SHARES)));
                props.noise().forEach(n -> add(new NoiseTrader(n)));
                props.momentum().forEach(n -> add(new MomentumTrader(n, STARTING_SHARES)));
                running = true;
                bots.forEach(r -> Thread.ofVirtual().name("bot-" + r.bot().name()).start(() -> loop(r)));
                Thread.ofVirtual().name("bots-valuation").start(this::valueLoop);
                log.info("Started {} bots at level {}", bots.size(), level);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void add(Bot bot) {
        OmsClient client = new OmsClient(http, props.omsUrl(), bot.name() + DOMAIN, props.password(), json, Duration.ofSeconds(3));
        BotStats stats = new BotStats();
        bots.add(new Running(bot, new InstrumentedExchange(client, stats, metrics, bot.kind()), client, stats));
    }

    @PreDestroy
    void stop() {
        running = false;
        if (market != null) {
            market.stop();
        }
    }

    private void loop(Running r) {
        SplittableRandom rnd = new SplittableRandom();
        while (running) {
            Level l = level;
            if (l == Level.OFF) {
                sleep(300);
                continue;
            }
            try {
                r.bot().step(r.exchange(), market, rnd);
            } catch (RuntimeException e) {
                r.stats().errors.incrementAndGet();
                r.stats().lastError = e.getMessage();
                sleep(2_000);                                      // the order service is probably restarting
            }
            long pause = r.bot().pauseMs() / l.speed;
            sleep(Math.max(5, (long) (pause * (0.7 + rnd.nextDouble() * 0.6))));
        }
    }

    /**
     * Every 10 s: each bot's trading result. That is what it gained by trading, not by holding: the change in
     * each holding since it started, valued at today's prices, plus the change in cash. A price move on
     * shares it held all along counts for nothing.
     */
    private void valueLoop() {
        while (running) {
            for (Running r : bots) {
                try {
                    Map<String, Long> now = new java.util.HashMap<>();
                    r.exchange().balances().forEach((asset, h) -> now.put(asset, h.total()));
                    if (now.isEmpty()) {
                        continue;
                    }
                    if (r.stats().start == null) {
                        r.stats().start = now;
                    }
                    r.stats().pnlPaise = tradingPnl(r.stats().start, now, market);
                } catch (RuntimeException e) {
                    // try again next round
                }
            }
            sleep(10_000);
        }
    }

    /** Change in holdings since {@code start}, at current prices (paise; one tick is 5 paise). */
    static long tradingPnl(Map<String, Long> start, Map<String, Long> now, Market market) {
        long pnl = 0;
        for (Map.Entry<String, Long> e : now.entrySet()) {
            long change = e.getValue() - start.getOrDefault(e.getKey(), 0L);
            if ("INR".equals(e.getKey())) {
                pnl += change;
            } else if (change != 0) {
                long px = market.last(e.getKey()) > 0 ? market.last(e.getKey()) : Math.round(market.fair(e.getKey()));
                pnl += change * px * 5;
            }
        }
        return pnl;
    }

    /** Demo: moves one symbol's fair value by {@code percent}. */
    public boolean shock(String symbol, double percent) {
        if (market == null || !market.symbols().contains(symbol)) {
            return false;
        }
        log.info("Shock: {} fair value {}{}%", symbol, percent >= 0 ? "+" : "", percent);
        market.shock(symbol, percent);
        return true;
    }

    public Level level() {
        return level;
    }

    public void level(Level l) {
        log.info("Bot level {} -> {}", level, l);
        level = l;
    }

    public Status status() {
        List<BotStatus> detail = new ArrayList<>();
        long orders = 0;
        long accepted = 0;
        long cancels = 0;
        for (Running r : bots) {
            BotStats s = r.stats();
            long n = s.orders.get();
            orders += n;
            accepted += s.accepted.get();
            cancels += s.cancels.get();
            Long pnl = s.pnlPaise;
            detail.add(new BotStatus(r.bot().name(), r.bot().kind(), n, s.accepted.get(), s.cancels.get(), s.errors.get(),
                    s.rejectsView(), n == 0 ? null : Math.round(s.placeNanos.get() / (double) n / 10_000) / 100.0,
                    pnl == null ? null : java.math.BigDecimal.valueOf(pnl, 2).toPlainString(), s.lastError));
        }
        return new Status(level, bots.size(), orders, accepted, cancels, detail);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
