package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engine.EventSink;
import dev.bullvane.engine.MatchingEngine;
import dev.bullvane.engine.Side;
import dev.bullvane.engine.TimeInForce;
import dev.bullvane.engineservice.EngineService;
import dev.bullvane.engineservice.SymbolStatus;
import dev.bullvane.protocol.CommandMessage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.redpanda.RedpandaContainer;
import tools.jackson.databind.JsonNode;

/**
 * The full phase 3 pipeline: order service → outbox → Redpanda → engine service (exactly-once Kafka
 * transactions) → Redpanda → settlement → PostgreSQL. Redpanda runs in Docker; the engine service runs
 * in this JVM so the test can kill and restart it.
 */
@SpringBootTest(properties = "bullvane.exchange.mode=kafka")
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KafkaPipelineTest extends TestSupport {

    static final RedpandaContainer REDPANDA = new RedpandaContainer("redpandadata/redpanda:v26.3.2");
    static EngineService engine;

    static {
        REDPANDA.start();
        engine = startEngine();
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry r) {
        useDatabase(r, "kafka_pipeline");
        r.add("bullvane.exchange.kafka-bootstrap", REDPANDA::getBootstrapServers);
    }

    @AfterAll
    static void shutdown() throws InterruptedException {
        engine.close();
    }

    @AfterEach
    void moneyIsConserved() {
        assertInvariantsHold();
    }

    @Test
    @Order(1)
    void ordersMatchAndSettleThroughKafka() {
        Trader alice = signupWithShares("SBIN", 100);
        Trader bob = signup();
        long sell = limit(alice, "SBIN", "SELL", "812.40", 30).get("id").asLong();
        long buy = limit(bob, "SBIN", "BUY", "813.00", 20).get("id").asLong();
        awaitSettled();

        JsonNode b = getAs(bob, "/v1/orders/" + buy);
        assertEquals("FILLED", b.get("status").asString());
        assertEquals("812.40", b.get("avgPrice").asString());
        assertEquals("PARTIALLY_FILLED", getAs(alice, "/v1/orders/" + sell).get("status").asString());
        assertEquals("20", balance(bob, "SBIN")[0]);
    }

    @Test
    @Order(2)
    void killingTheEngineLosesNothingAndRebuildsTheSameBooks() throws Exception {
        Trader maker = signupWithShares("SBIN", 1_000);
        Trader taker = signup();
        for (int i = 0; i < 15; i++) {
            limit(maker, "SBIN", "SELL", String.format("%.2f", 813.00 + i * 0.05), 10);
            limit(taker, "SBIN", "BUY", String.format("%.2f", 811.00 - i * 0.05), 10);
        }
        awaitSettled();

        // Kill the engine. Orders keep being accepted: they wait in Kafka.
        engine.close();
        List<Long> placedWhileDown = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            placedWhileDown.add(limit(taker, "SBIN", "BUY", "813.20", 7).get("id").asLong());
        }
        Thread.sleep(500);
        for (long id : placedWhileDown) {
            assertEquals("PENDING_NEW", getAs(taker, "/v1/orders/" + id).get("status").asString(), "nothing matches while the engine is down");
        }

        // Restart: it replays the log, then processes the queued orders.
        engine = startEngine();
        awaitSettled();
        for (long id : placedWhileDown) {
            assertEquals("FILLED", getAs(taker, "/v1/orders/" + id).get("status").asString());
        }
        assertTrue(engine.status().partitions().stream().anyMatch(p -> p.replayedOnStart() > 0), "the restart replayed the log");

        // The book after a crash and restart equals a clean replay of the whole command log.
        assertEquals(cleanReplayHash("SBIN"), symbol("SBIN").stateHash());
    }

    @Test
    @Order(3)
    void aSecondEngineInstanceFencesTheFirstSoOnlyOneEverPublishes() throws Exception {
        EngineService old = engine;
        EngineService standby = startEngine();           // initTransactions bumps every partition's epoch

        Trader alice = signupWithShares("TATAPOWER", 100);
        Trader bob = signup();
        limit(alice, "TATAPOWER", "SELL", "388.60", 40);
        long buy = limit(bob, "TATAPOWER", "BUY", "388.60", 40).get("id").asLong();
        awaitSettled();

        assertEquals("FILLED", getAs(bob, "/v1/orders/" + buy).get("status").asString());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM fills WHERE order_id = ?").param(buy).query(Long.class).single(),
                "settled exactly once");
        long deadline = System.currentTimeMillis() + 10_000;
        while (old.status().partitions().stream().noneMatch(p -> "FENCED".equals(p.state()))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(old.status().partitions().stream().anyMatch(p -> "FENCED".equals(p.state())), "the old instance was fenced");
        old.close();
        engine = standby;
        assertEquals(cleanReplayHash("TATAPOWER"), symbol("TATAPOWER").stateHash());
    }

    private static EngineService startEngine() {
        EngineService e = new EngineService(REDPANDA.getBootstrapServers()).start();
        long deadline = System.currentTimeMillis() + 60_000;
        while (!e.live()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("engine service did not become live: " + e.status());
            }
            Thread.onSpinWait();
        }
        return e;
    }

    private SymbolStatus symbol(String s) {
        return engine.status().symbols().stream().filter(x -> x.symbol().equals(s)).findFirst().orElseThrow();
    }

    /** Rebuilds the symbol's book from the outbox (the source of every command) in a fresh engine. */
    private String cleanReplayHash(String symbol) {
        MatchingEngine fresh = new MatchingEngine(symbol, EventSink.NOOP);
        db.sql("SELECT seq, command, order_id, user_id, side, tif, price_ticks, qty FROM outbox WHERE symbol = ? ORDER BY seq")
                .param(symbol)
                .query(rs -> {
                    String side = rs.getString(5);
                    String tif = rs.getString(6);
                    fresh.process(rs.getLong(1), new CommandMessage(symbol, rs.getLong(1), rs.getString(2), rs.getLong(3),
                            rs.getLong(4), side == null ? null : Side.valueOf(side), tif == null ? null : TimeInForce.valueOf(tif),
                            rs.getLong(7), rs.getLong(8)).toCommand());
                });
        return Long.toHexString(fresh.stateHash());
    }
}
