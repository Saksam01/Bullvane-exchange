package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.bullvane.oms.auth.TokenService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Circuit breakers end to end: through the API, the outbox, the engine and settlement. TCS is used only here. */
class HaltTest extends IntegrationTest {

    static final String SYMBOL = "TCS";

    @Autowired
    TokenService tokens;

    @AfterEach
    void leaveItTrading() {
        if ("HALTED".equals(symbol().get("status").asString())) {
            admin("resume");
            awaitStatus("TRADING");
        }
    }

    @Test
    void anAdminHaltStopsNewOrdersButNotCancelsUntilResumed() {
        Trader bob = signup();
        long resting = limit(bob, SYMBOL, "BUY", price(-0.02), 2).get("id").asLong();
        awaitSettled();

        JsonNode sent = admin("halt");
        assertEquals("HALT", sent.get("command").asString());
        awaitStatus("HALTED");
        assertEquals("MANUAL", symbol().get("haltReason").asString());
        assertTrue(symbol().get("haltedUntil").isNull(), "a manual halt waits for an admin");

        JsonNode refused = call(post("/v1/orders").header("Authorization", "Bearer " + bob.token())
                .header("Idempotency-Key", "halted-" + bob.id()).contentType("application/json")
                .content("{\"symbol\":\"TCS\",\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"" + price(-0.02) + "\",\"qty\":1}"), 422);
        assertEquals("SYMBOL_HALTED", refused.at("/error/code").asString());

        cancel(bob, resting);                              // cancels still go through while halted
        awaitSettled();
        assertEquals("CANCELLED", getAs(bob, "/v1/orders/" + resting).get("status").asString());

        admin("resume");
        awaitStatus("TRADING");
        assertTrue(symbol().get("haltReason").isNull());
        assertInvariantsHold();
    }

    @Test
    void aTradeTooFarFromTheReferenceHaltsTheSymbolThenItResumesByItself() {
        admin("halt");                                     // halt + resume: the reference becomes the last price
        awaitStatus("HALTED");
        admin("resume");
        awaitStatus("TRADING");

        Trader alice = signupWithShares(SYMBOL, 100);
        Trader bob = signup();
        String p = price(0);
        limit(alice, SYMBOL, "SELL", p, 5);
        limit(bob, SYMBOL, "BUY", p, 5);                   // trades at the reference
        awaitSettled();

        String jump = price(0.07);                         // 7% up: the API's 10% band allows it, the engine's 5% doesn't
        long ask = limit(alice, SYMBOL, "SELL", jump, 5).get("id").asLong();
        long bid = limit(bob, SYMBOL, "BUY", jump, 5).get("id").asLong();
        awaitSettled();
        awaitStatus("HALTED");

        JsonNode s = symbol();
        assertEquals("PRICE_BAND", s.get("haltReason").asString());
        assertFalse(s.get("haltedUntil").isNull(), "a price-band halt has an end time");
        JsonNode b = getAs(bob, "/v1/orders/" + bid);
        assertEquals("CANCELLED", b.get("status").asString());
        assertEquals("CIRCUIT_BREAKER", b.get("reason").asString());
        assertEquals(0, b.get("filledQty").asLong(), "nothing printed outside the band");
        assertEquals("0.00", balance(bob, "INR")[1], "Bob's reservation was released");
        assertEquals("NEW", getAs(alice, "/v1/orders/" + ask).get("status").asString(), "the ask still rests");

        db.sql("UPDATE symbols SET halted_until = now() WHERE symbol = ?").param(SYMBOL).update();   // fast-forward
        awaitStatus("TRADING");                            // the order service sent RESUME by itself

        cancel(alice, ask);
        awaitSettled();
        assertInvariantsHold();
    }

    private JsonNode admin(String action) {
        Trader a = signup();
        String token = tokens.issue(a.id(), "ops@test.dev", "ADMIN").accessToken();
        return call(post("/v1/admin/symbols/" + SYMBOL + "/" + action).header("Authorization", "Bearer " + token), 202);
    }

    private JsonNode symbol() {
        for (JsonNode s : call(get("/v1/symbols"), 200)) {
            if (SYMBOL.equals(s.get("symbol").asString())) {
                return s;
            }
        }
        throw new AssertionError(SYMBOL + " not listed");
    }

    private void awaitStatus(String status) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!status.equals(symbol().get("status").asString())) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(SYMBOL + " never became " + status + ": " + symbol());
            }
            awaitSettled();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** The last price (or the reference price before any trade) moved by {@code pct}, on the Rs 0.05 grid. */
    private String price(double pct) {
        JsonNode s = symbol();
        BigDecimal base = new BigDecimal(s.get("lastPrice").isNull() ? s.get("refPrice").asString() : s.get("lastPrice").asString());
        BigDecimal ticks = base.multiply(BigDecimal.valueOf(1 + pct)).multiply(BigDecimal.valueOf(20)).setScale(0, RoundingMode.HALF_UP);
        return ticks.divide(BigDecimal.valueOf(20)).setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }
}
