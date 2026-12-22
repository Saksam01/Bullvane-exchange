package dev.bullvane.bots;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.Map;

/** Counts every result and times every order, per bot (status API) and per kind (Prometheus). */
final class InstrumentedExchange implements Exchange {

    private final Exchange inner;
    private final BotStats stats;
    private final MeterRegistry metrics;
    private final String kind;
    private final Timer placeTimer;

    InstrumentedExchange(Exchange inner, BotStats stats, MeterRegistry metrics, String kind) {
        this.inner = inner;
        this.stats = stats;
        this.metrics = metrics;
        this.kind = kind;
        this.placeTimer = Timer.builder("bot.order.place").tag("kind", kind).publishPercentileHistogram().register(metrics);
    }

    @Override
    public Placed place(Order order) {
        long t0 = System.nanoTime();
        Placed p = inner.place(order);
        long took = System.nanoTime() - t0;
        placeTimer.record(java.time.Duration.ofNanos(took));
        stats.placeNanos.addAndGet(took);
        stats.orders.incrementAndGet();
        if (p.accepted()) {
            stats.accepted.incrementAndGet();
        } else {
            stats.rejected(p.code());
        }
        metrics.counter("bot.orders", "kind", kind, "result", p.accepted() ? "accepted" : p.code()).increment();
        return p;
    }

    @Override
    public void cancel(long orderId) {
        inner.cancel(orderId);
        stats.cancels.incrementAndGet();
        metrics.counter("bot.cancels", "kind", kind).increment();
    }

    @Override
    public List<OpenOrder> openOrders(String symbol) {
        return inner.openOrders(symbol);
    }

    @Override
    public Map<String, Holding> balances() {
        return inner.balances();
    }
}
