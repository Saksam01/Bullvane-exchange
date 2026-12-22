package dev.bullvane.engineservice;

import dev.bullvane.protocol.Topics;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/** Starts one {@link PartitionWorker} thread per partition of the command log. */
public final class EngineService implements AutoCloseable {

    public record PartitionStatus(int partition, String state, long replayedOnStart, long rebuildMillis) {
    }

    public record Status(List<PartitionStatus> partitions, List<SymbolStatus> symbols) {
    }

    private final String bootstrap;
    private final List<PartitionWorker> workers = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private final Map<String, SymbolStatus> symbols = new ConcurrentHashMap<>();

    public EngineService(String bootstrap) {
        this.bootstrap = bootstrap;
    }

    public EngineService start() {
        Topics.ensure(bootstrap);
        IntStream.range(0, Topics.PARTITIONS).forEach(p -> {
            PartitionWorker w = new PartitionWorker(p, bootstrap, symbols);
            workers.add(w);
            threads.add(Thread.ofPlatform().name("engine-p" + p).start(w));
        });
        return this;
    }

    public Status status() {
        return new Status(
                workers.stream().map(w -> new PartitionStatus(w.partition(), w.state(), w.replayed(), w.rebuildMillis())).toList(),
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
