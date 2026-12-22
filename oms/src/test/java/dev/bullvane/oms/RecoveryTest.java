package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.bullvane.oms.exchange.OutboxRelay;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Kill an engine's in-memory state mid-session and check it comes back identical: same state hash,
 * same resting orders, and those orders still trade afterwards. Uses ONGC (reference 271.35).
 */
class RecoveryTest extends IntegrationTest {

    @Autowired
    OutboxRelay relay;

    @Test
    void aCrashedEngineRebuildsTheExactSameBookFromTheLog() {
        Trader maker = signupWithShares("ONGC", 1_000);
        Trader taker = signup();
        for (int i = 0; i < 20; i++) {
            limit(maker, "ONGC", "SELL", String.format("%.2f", 272.00 + i * 0.05), 10);
            limit(taker, "ONGC", "BUY", String.format("%.2f", 270.00 - i * 0.05), 10);
        }
        limit(taker, "ONGC", "BUY", "272.20", 35);                  // trades through several levels
        long resting = limit(maker, "ONGC", "SELL", "273.50", 7).get("id").asLong();
        awaitSettled();

        OutboxRelay.EngineStatus before = status("ONGC");
        relay.crash("ONGC");
        awaitRebuild("ONGC", before.rebuilds());
        OutboxRelay.EngineStatus after = status("ONGC");

        assertEquals(before.stateHash(), after.stateHash(), "rebuilt book is identical");
        assertEquals(before.restingOrders(), after.restingOrders());
        assertEquals(before.bestBid(), after.bestBid());
        assertEquals(before.bestAsk(), after.bestAsk());

        // And it still works: buying everything up to 273.50 reaches the order placed before the crash.
        limit(taker, "ONGC", "BUY", "273.50", 500);
        awaitSettled();
        JsonNode o = getAs(maker, "/v1/orders/" + resting);
        assertEquals("FILLED", o.get("status").asString());
        assertInvariantsHold();
    }

    private OutboxRelay.EngineStatus status(String symbol) {
        return relay.status().stream().filter(s -> s.symbol().equals(symbol)).findFirst().orElseThrow();
    }

    private void awaitRebuild(String symbol, long previous) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (status(symbol).rebuilds() == previous) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("engine did not rebuild");
            }
            Thread.onSpinWait();
        }
    }
}
