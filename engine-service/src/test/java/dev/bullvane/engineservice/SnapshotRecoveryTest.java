package dev.bullvane.engineservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engine.EngineSnapshot;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.CommandMessage;
import dev.bullvane.protocol.SnapshotMessage;
import dev.bullvane.protocol.Topics;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.redpanda.RedpandaContainer;

/**
 * The engine service against a real Redpanda: snapshots are written while trading, a restart restores from
 * the latest one and replays only the commands after it, and the books come out identical to a full replay
 * of the log, even when the latest snapshot is corrupt.
 */
class SnapshotRecoveryTest {

    static final RedpandaContainer REDPANDA = new RedpandaContainer("redpandadata/redpanda:v26.3.2");
    static final int COMMANDS = 3_000;
    static final List<String> SYMBOLS = List.of("INFY", "TCS");          // partitions 2 and 8, as in production
    static final Map<String, Integer> PARTITION = Map.of("INFY", 2, "TCS", 8);
    static final Map<String, Long> SENT = new TreeMap<>();   // commands per symbol = its committed offset at the end
    static final EngineService.Options OPTIONS = new EngineService.Options(300, 60_000, 400, true);

    @BeforeAll
    static void start() {
        REDPANDA.start();
        Topics.ensure(REDPANDA.getBootstrapServers());
    }

    @AfterAll
    static void stop() {
        REDPANDA.stop();
    }

    @Test
    void aRestartRestoresTheLatestSnapshotAndMatchesAFullReplay() throws Exception {
        produceRandomCommands();

        Map<String, String> live;
        try (EngineService first = new EngineService(REDPANDA.getBootstrapServers(), OPTIONS)) {
            first.start();
            awaitAllApplied(first);
            live = hashes(first);
            long written = first.status().partitions().stream().mapToLong(EngineService.PartitionStatus::snapshotsWritten).sum();
            assertTrue(written >= 2 * (COMMANDS / 2 / 400) - 2, "snapshots written while trading: " + written);
        }

        try (EngineService second = new EngineService(REDPANDA.getBootstrapServers(), OPTIONS)) {
            second.start();
            awaitLive(second);
            assertEquals(live, hashes(second), "restored from snapshots");
            for (String s : SYMBOLS) {
                EngineService.PartitionStatus p = partition(second, PARTITION.get(s));
                assertTrue(p.restoredFromOffset() > 0, s + " started from a snapshot");
                assertTrue(p.replayedOnStart() < 400, s + " replayed only the tail: " + p.replayedOnStart());
            }
        }

        EngineService.Options fullReplay = new EngineService.Options(300, 60_000, 400, false);
        try (EngineService third = new EngineService(REDPANDA.getBootstrapServers(), fullReplay)) {
            third.start();
            awaitLive(third);
            assertEquals(live, hashes(third), "a full replay of the log gives the same books");
        }

        // A corrupt snapshot (its recorded hash doesn't match its contents) is ignored, not trusted.
        try (KafkaProducer<String, byte[]> p = producer()) {
            EngineSnapshot bogus = new EngineSnapshot("INFY", 1, 1, 0, 300, 60_000, 0, 0, 0, false,
                    new long[]{1, 1, 31_000, 5}, new long[0], 42);
            p.send(new ProducerRecord<>(Topics.SNAPSHOTS, 2, SnapshotMessage.key(2),
                    Codec.encode(new SnapshotMessage(2, SENT.get("INFY"), List.of(bogus))))).get();
        }
        try (EngineService fourth = new EngineService(REDPANDA.getBootstrapServers(), OPTIONS)) {
            fourth.start();
            awaitLive(fourth);
            assertEquals(live, hashes(fourth), "fell back to a full replay");
            assertEquals(-1, partition(fourth, 2).restoredFromOffset());

            // INFY's full replay is not covered by any snapshot. Its first live batch must write one, or every
            // restart would replay the whole log again until another snapshotEvery commands had gone by.
            try (KafkaProducer<String, byte[]> p = producer()) {
                for (String symbol : SYMBOLS) {
                    CommandMessage cancel = new CommandMessage(symbol, SENT.get(symbol) + 1, CommandMessage.CANCEL, 999_999, 1, null, null, 0, 0);
                    p.send(new ProducerRecord<>(Topics.COMMANDS, PARTITION.get(symbol), symbol, Codec.encode(cancel)));
                }
                p.flush();
            }
            long deadline = System.currentTimeMillis() + 30_000;
            while (partition(fourth, 2).snapshotsWritten() == 0) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("no snapshot after replaying the whole log: " + fourth.status());
                }
                Thread.sleep(100);
            }
            assertEquals(0, partition(fourth, 8).snapshotsWritten(), "TCS restored from a snapshot with a short tail: nothing to cover");
        }
    }

    private static void produceRandomCommands() throws Exception {
        SplittableRandom rnd = new SplittableRandom(7);
        Map<String, Long> seq = new TreeMap<>();
        long id = 1;
        try (KafkaProducer<String, byte[]> p = producer()) {
            for (int i = 0; i < COMMANDS; i++) {
                String symbol = SYMBOLS.get(rnd.nextInt(SYMBOLS.size()));
                long s = seq.merge(symbol, 1L, Long::sum);
                CommandMessage cmd = rnd.nextInt(10) < 2 && id > 10
                        ? new CommandMessage(symbol, s, CommandMessage.CANCEL, id - 1 - rnd.nextInt(10), 1 + rnd.nextInt(4), null, null, 0, 0)
                        : new CommandMessage(symbol, s, CommandMessage.NEW_ORDER, id++, 1 + rnd.nextInt(4),
                                rnd.nextBoolean() ? Side.BUY : Side.SELL, rnd.nextInt(4) == 0 ? TimeInForce.IOC : TimeInForce.GTC,
                                31_000 + rnd.nextInt(120) - 60, 1 + rnd.nextInt(50));
                if (i == COMMANDS / 3) {
                    cmd = new CommandMessage(symbol, s, CommandMessage.HALT, 0, 0, null, null, 0, 0);
                } else if (i == COMMANDS / 3 + 50) {
                    cmd = new CommandMessage(symbol, s, CommandMessage.RESUME, 0, 0, null, null, 0, 0);
                }
                p.send(new ProducerRecord<>(Topics.COMMANDS, PARTITION.get(symbol), symbol, Codec.encode(cmd)));
            }
            p.flush();
        }
        SENT.putAll(seq);
    }

    private static KafkaProducer<String, byte[]> producer() {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, REDPANDA.getBootstrapServers());
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        return new KafkaProducer<>(p);
    }

    private static void awaitAllApplied(EngineService e) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            long lag = e.status().partitions().stream().filter(p -> PARTITION.containsValue(p.partition()))
                    .mapToLong(p -> "LIVE".equals(p.state()) ? 0 : 1).sum();
            long seen = e.status().symbols().stream().mapToLong(SymbolStatus::lastSeq).sum();
            if (lag == 0 && seen == COMMANDS) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("engine did not apply all commands: " + e.status());
    }

    private static void awaitLive(EngineService e) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (e.status().partitions().stream().allMatch(p -> "LIVE".equals(p.state())) && e.status().symbols().size() == SYMBOLS.size()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("engine did not come up: " + e.status());
    }

    private static Map<String, String> hashes(EngineService e) {
        return e.status().symbols().stream().collect(Collectors.toMap(SymbolStatus::symbol, SymbolStatus::stateHash, (a, b) -> a, TreeMap::new));
    }

    private static EngineService.PartitionStatus partition(EngineService e, int p) {
        return e.status().partitions().stream().filter(s -> s.partition() == p).findFirst().orElseThrow();
    }
}
