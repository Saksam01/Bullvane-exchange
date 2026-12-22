package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** End to end through HTTP: place, match, settle, cancel. Uses INFY (reference price 1,561.30). */
class OrderLifecycleTest extends IntegrationTest {

    @AfterEach
    void moneyIsConserved() {
        assertInvariantsHold();
    }

    @Test
    void newAccountsStartWithTenLakhOfVirtualCash() {
        Trader t = signup();
        assertArrayEquals(new String[]{"1000000.00", "0.00"}, balance(t, "INR"));
        JsonNode ledger = getAs(t, "/v1/ledger");
        assertEquals("MINT", ledger.get(0).get("type").asString());
    }

    @Test
    void aCrossingBuyTradesAtTheSellersPriceAndSettlesExactly() {
        Trader alice = signupWithShares("INFY", 100);
        Trader bob = signup();

        long sell = limit(alice, "INFY", "SELL", "1561.30", 10).get("id").asLong();
        awaitSettled();
        assertArrayEquals(new String[]{"90", "10"}, balance(alice, "INFY"), "shares reserved before matching");

        JsonNode buy = limit(bob, "INFY", "BUY", "1565.00", 10);
        assertEquals("15654.69", buy.get("reserved").asString());
        awaitSettled();

        // Trade at 1,561.30 x 10 = 15,613.00. Bob is the taker (3 bps = 4.68), Alice the maker (1 bp = 1.56).
        // Bob reserved 15,650.00 + 4.69 and gets back everything he didn't use.
        JsonNode bobOrder = getAs(bob, "/v1/orders/" + buy.get("id").asLong());
        assertEquals("FILLED", bobOrder.get("status").asString());
        assertEquals("1561.30", bobOrder.get("avgPrice").asString());
        assertArrayEquals(new String[]{"984382.32", "0.00"}, balance(bob, "INR"));
        assertArrayEquals(new String[]{"10", "0"}, balance(bob, "INFY"));

        assertEquals("FILLED", getAs(alice, "/v1/orders/" + sell).get("status").asString());
        assertArrayEquals(new String[]{"1015611.44", "0.00"}, balance(alice, "INR"));
        assertArrayEquals(new String[]{"90", "0"}, balance(alice, "INFY"));

        JsonNode bobFill = getAs(bob, "/v1/fills").get(0);
        assertEquals("TAKER", bobFill.get("liquidity").asString());
        assertEquals("4.68", bobFill.get("fee").asString());
        JsonNode aliceFill = getAs(alice, "/v1/fills").get(0);
        assertEquals("MAKER", aliceFill.get("liquidity").asString());
        assertEquals("1.56", aliceFill.get("fee").asString());
    }

    @Test
    void cancellingARestingOrderReleasesItsReservation() {
        Trader bob = signup();
        long id = limit(bob, "INFY", "BUY", "1500.00", 5).get("id").asLong();
        awaitSettled();
        assertEquals("NEW", getAs(bob, "/v1/orders/" + id).get("status").asString());
        assertEquals("7502.25", balance(bob, "INR")[1]);     // 7,500.00 + 2.25 worst-case fee

        cancel(bob, id);
        awaitSettled();

        JsonNode order = getAs(bob, "/v1/orders/" + id);
        assertEquals("CANCELLED", order.get("status").asString());
        assertEquals("USER", order.get("reason").asString());
        assertArrayEquals(new String[]{"1000000.00", "0.00"}, balance(bob, "INR"));
    }

    @Test
    void repeatedCancelRequestsSendTheEngineOneCommand() throws Exception {
        Trader bob = signup();
        long id = limit(bob, "INFY", "BUY", "1500.00", 5).get("id").asLong();

        assertTrue(cancel(bob, id).get("cancelRequested").asBoolean());
        // Retries or double clicks. The engine may answer in between, so each one either finds the cancel
        // already on its way (202, nothing new sent) or the order already cancelled (422). Never a new command.
        for (int i = 0; i < 5; i++) {
            org.springframework.test.web.servlet.MvcResult r = mvc.perform(org.springframework.test.web.servlet.request
                    .MockMvcRequestBuilders.delete("/v1/orders/" + id).header("Authorization", "Bearer " + bob.token())).andReturn();
            int status = r.getResponse().getStatus();
            assertTrue(status == 202 || status == 422, "status " + status);
        }
        assertEquals(1, db.sql("SELECT COUNT(*) FROM outbox WHERE order_id = ? AND command = 'CANCEL'")
                .param(id).query(Long.class).single(), "one CANCEL command, however often it was asked");

        awaitSettled();
        assertEquals("CANCELLED", getAs(bob, "/v1/orders/" + id).get("status").asString());
        JsonNode late = call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .delete("/v1/orders/" + id).header("Authorization", "Bearer " + bob.token()), 422);
        assertEquals("ORDER_NOT_OPEN", late.at("/error/code").asString(), "once cancelled it is no longer open");
    }

    @Test
    void aMarketOrderTakesWhatIsThereAndCancelsTheRest() {
        Trader alice = signupWithShares("RELIANCE", 50);
        Trader bob = signup();
        limit(alice, "RELIANCE", "SELL", "2915.00", 5);
        awaitSettled();

        JsonNode market = order(bob, "{\"symbol\":\"RELIANCE\",\"side\":\"BUY\",\"type\":\"MARKET\",\"qty\":100}");
        awaitSettled();

        JsonNode o = getAs(bob, "/v1/orders/" + market.get("id").asLong());
        assertTrue(o.get("filledQty").asLong() >= 5, "took at least Alice's 5");
        assertEquals("CANCELLED", o.get("status").asString());
        assertEquals("0.00", balance(bob, "INR")[1], "nothing left reserved");
    }

    @Test
    void cancellingAnOrderThatAlreadyFilledIsRefused() {
        Trader alice = signupWithShares("BHARTIARTL", 10);
        Trader bob = signup();
        long sell = limit(alice, "BHARTIARTL", "SELL", "1285.00", 10).get("id").asLong();
        limit(bob, "BHARTIARTL", "BUY", "1285.00", 10);
        awaitSettled();

        JsonNode r = call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .delete("/v1/orders/" + sell).header("Authorization", "Bearer " + alice.token()), 422);
        assertEquals("ORDER_NOT_OPEN", r.at("/error/code").asString());
    }

    @Test
    void aUserCannotSeeOrCancelSomeoneElsesOrder() {
        Trader alice = signup();
        Trader eve = signup();
        long id = limit(alice, "INFY", "BUY", "1500.00", 1).get("id").asLong();

        call(get("/v1/orders/" + id).header("Authorization", "Bearer " + eve.token()), 404);
        call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .delete("/v1/orders/" + id).header("Authorization", "Bearer " + eve.token()), 404);
    }

    @Test
    void aSweepAcrossSeveralSellersProducesOneFillPerTrade() {
        List<Trader> sellers = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Trader s = signupWithShares("HDFCBANK", 10);
            sellers.add(s);
            limit(s, "HDFCBANK", "SELL", "165" + (5 + i) + ".00", 10);
        }
        Trader bob = signup();
        awaitSettled();
        long id = limit(bob, "HDFCBANK", "BUY", "1658.00", 25).get("id").asLong();
        awaitSettled();

        JsonNode fills = getAs(bob, "/v1/fills");
        assertTrue(fills.size() >= 3);
        assertEquals(25, getAs(bob, "/v1/orders/" + id).get("filledQty").asLong());
    }
}
