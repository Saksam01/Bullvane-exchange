package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/** Idempotency, risk checks and authentication. Uses TCS (reference price 3,908.65). */
class OrderApiValidationTest extends IntegrationTest {

    static final String BUY_ONE = "{\"symbol\":\"TCS\",\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":3900.00,\"qty\":1}";

    @AfterEach
    void moneyIsConserved() {
        assertInvariantsHold();
    }

    @Test
    void retryingWithTheSameKeyReturnsTheSameOrder() {
        Trader t = signup();
        MvcResult first = placeRaw(t, "key-1", BUY_ONE);
        MvcResult second = placeRaw(t, "key-1", BUY_ONE);

        assertStatus(first, 201);
        assertStatus(second, 201);
        assertEquals(parse(first).get("id"), parse(second).get("id"));
        assertEquals(1, getAs(t, "/v1/orders").size());
    }

    @Test
    void concurrentRetriesWithTheSameKeyCreateExactlyOneOrder() throws Exception {
        Trader t = signup();
        List<Callable<MvcResult>> calls = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            calls.add(() -> placeRaw(t, "storm", BUY_ONE));
        }
        Set<String> bodies = new HashSet<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            for (Future<MvcResult> f : pool.invokeAll(calls)) {
                assertStatus(f.get(), 201);
                bodies.add(f.get().getResponse().getContentAsString());
            }
        }
        assertEquals(1, bodies.size(), "every retry saw the same response");
        assertEquals(1, getAs(t, "/v1/orders").size());
        assertEquals("3901.17", balance(t, "INR")[1], "reserved once, not 16 times");
    }

    @Test
    void reusingAKeyForADifferentOrderIsRejected() {
        Trader t = signup();
        assertStatus(placeRaw(t, "key-2", BUY_ONE), 201);
        MvcResult r = placeRaw(t, "key-2", BUY_ONE.replace("\"qty\":1", "\"qty\":2"));
        assertStatus(r, 422);
        assertEquals("IDEMPOTENCY_KEY_REUSED", parse(r).at("/error/code").asString());
    }

    @Test
    void aMissingKeyIsABadRequest() {
        MvcResult r = placeRaw(signup(), null, BUY_ONE);
        assertStatus(r, 400);
        assertEquals("IDEMPOTENCY_KEY_REQUIRED", parse(r).at("/error/code").asString());
    }

    @Test
    void insufficientFundsIsRejectedAndTheRejectionIsReplayedOnRetry() throws Exception {
        Trader t = signup();
        String tooBig = BUY_ONE.replace("\"qty\":1", "\"qty\":1000");   // about 39 lakh
        MvcResult first = placeRaw(t, "big", tooBig);
        MvcResult retry = placeRaw(t, "big", tooBig);

        assertStatus(first, 422);
        assertEquals("INSUFFICIENT_FUNDS", parse(first).at("/error/code").asString());
        assertEquals(first.getResponse().getContentAsString(), retry.getResponse().getContentAsString());
        assertEquals("0.00", balance(t, "INR")[1]);
        assertEquals(0, getAs(t, "/v1/orders").size());
    }

    @Test
    void sellingSharesYouDontHaveIsRejected() {
        MvcResult r = placeRaw(signup(), "s", BUY_ONE.replace("BUY", "SELL"));
        assertStatus(r, 422);
        assertEquals("INSUFFICIENT_SHARES", parse(r).at("/error/code").asString());
    }

    @Test
    void pricesOutsideTheBandOrOffTheTickAreRejected() {
        Trader t = signup();
        assertCode(placeRaw(t, "a", BUY_ONE.replace("3900.00", "5000.00")), "PRICE_OUTSIDE_BAND");
        assertCode(placeRaw(t, "b", BUY_ONE.replace("3900.00", "3900.03")), "INVALID_PRICE");
        assertCode(placeRaw(t, "c", BUY_ONE.replace("TCS", "NOPE")), "UNKNOWN_SYMBOL");
        assertCode(placeRaw(t, "d", "{\"symbol\":\"TCS\",\"side\":\"BUY\",\"type\":\"MARKET\",\"tif\":\"GTC\",\"qty\":1}"),
                "INVALID_TIME_IN_FORCE");
    }

    @Test
    void malformedRequestsFailValidation() {
        MvcResult r = placeRaw(signup(), "v", BUY_ONE.replace("\"qty\":1", "\"qty\":0"));
        assertStatus(r, 400);
        assertEquals("VALIDATION_FAILED", parse(r).at("/error/code").asString());
    }

    @Test
    void requestsWithoutAValidTokenAreUnauthorized() throws Exception {
        assertEquals(401, mvc.perform(get("/v1/balances")).andReturn().getResponse().getStatus());
        assertEquals(401, mvc.perform(get("/v1/balances").header("Authorization", "Bearer not-a-jwt"))
                .andReturn().getResponse().getStatus());
        assertEquals(200, mvc.perform(get("/v1/symbols")).andReturn().getResponse().getStatus(), "symbols are public");
    }

    @Test
    void aSymbolThatNeverTradedHasNoLastPrice() throws Exception {
        db.sql("UPDATE symbols SET last_price_ticks = NULL WHERE symbol = 'WIPRO'").update();
        db.sql("UPDATE symbols SET last_price_ticks = 31227 WHERE symbol = 'INFY'").update();
        JsonNode symbols = call(get("/v1/symbols"), 200);
        for (JsonNode s : symbols) {
            switch (s.get("symbol").asString()) {
                case "WIPRO" -> assertTrue(s.get("lastPrice").isNull(), "not \"0.00\": " + s);
                case "INFY" -> assertEquals("1561.35", s.get("lastPrice").asString());
                default -> { }
            }
        }
    }

    @Test
    void refreshTokensRotateAndAReusedOneRevokesTheSession() throws Exception {
        String email = "rotate-" + System.nanoTime() + "@test.dev";
        JsonNode s = call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/auth/signup")
                .contentType("application/json")
                .content("{\"email\":\"" + email + "\",\"password\":\"correct-horse-battery\",\"displayName\":\"R\"}"), 201);
        String r1 = s.get("refreshToken").asString();

        JsonNode next = refresh(r1, 200);
        String r2 = next.get("refreshToken").asString();

        refresh(r1, 401);          // r1 was already used: treated as stolen...
        refresh(r2, 401);          // ...so every session of the user is revoked
    }

    private JsonNode refresh(String token, int expected) {
        return call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/auth/refresh")
                .contentType("application/json").content("{\"refreshToken\":\"" + token + "\"}"), expected);
    }

    private void assertCode(MvcResult r, String code) {
        assertStatus(r, 422);
        assertEquals(code, parse(r).at("/error/code").asString());
    }
}
