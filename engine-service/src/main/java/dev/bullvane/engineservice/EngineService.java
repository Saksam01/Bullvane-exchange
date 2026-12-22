package dev.bullvane.engineservice;

import dev.bullvane.protocol.Topics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/** Starts one {@link PartitionWorker} thread per partition of the command log. */
public final class EngineService implements AutoCloseable {

    public record PartitionStatus(int partition, String state, long replayedOnStart, long rebuildMillis, long restarts) {
    }

    public record Status(List<PartitionStatus> partitions, List<SymbolStatus> symbols) {
    }

    private final String bootstrap;
    private final List<PartitionWorker> workers = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private final Map<String, SymbolStatus> symbols = new ConcurrentHashMap<>();
    private final PrometheusMeterRegistry metrics = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

    public EngineService(String bootstrap) {
        this.bootstrap = bootstrap;
        metrics.config().commonTags("service", "engine");
        new JvmMemoryMetrics().bindTo(metrics);
        new JvmGcMetrics().bindTo(metrics);
        new JvmThreadMetrics().bindTo(metrics);
        new ProcessorMetrics().bindTo(metrics);
    }

    /** Prometheus text format, for {@code GET /metrics}. */
    public String scrape() {
        return metrics.scrape();
    }

    public EngineService start() {
        Topics.ensure(bootstrap);
        IntStream.range(0, Topics.PARTITIONS).forEach(p -> {
            PartitionWorker w = new PartitionWorker(p, bootstrap, symbols, metrics);
            workers.add(w);
            threads.add(Thread.ofPlatform().name("engine-p" + p).start(w));
        });
        Gauge.builder("engine.resting.orders", symbols, m -> m.values().stream().mapToInt(SymbolStatus::restingOrders).sum())
                .description("resting orders across all books").register(metrics);
        return this;
    }

    public Status status() {
        return new Status(
                workers.stream().map(w -> new PartitionStatus(w.partition(), w.state(), w.replayed(), w.rebuildMillis(), w.restarts())).toList(),
                symbols.values().stream().sorted(Comparator.comparing(SymbolStatus::symbol)).toList());
    }

    /** True once every partition has finished rebuilding and is consuming live commands. */
    public boolean live() {
        return workers.stream().allMatch(w -> "LIVE".equals(w.state()));
    }

    @Override
    public void close() throws InterruptedException {
        workers.forEach(PartitionWorker::stop);
        for (Thread t : threads) {
            t.join(10_000);
        }
    }
}
