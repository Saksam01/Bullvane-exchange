package dev.bullvane.bots;

import java.util.List;
import java.util.Map;

/** What a bot can do. {@link OmsClient} does it over the public HTTP API; tests use a fake. */
public interface Exchange {

    /** A new order. {@code priceTicks} is ignored for MARKET. */
    record Order(String symbol, String side, String type, String tif, long priceTicks, long qty) {
    }

    /** Outcome of placing: {@code orderId} > 0 if accepted, else {@code code} says why (e.g. INSUFFICIENT_FUNDS). */
    record Placed(long orderId, String code) {
        boolean accepted() {
            return orderId > 0;
        }
    }

    record OpenOrder(long id, String symbol, String side, long priceTicks, long remaining) {
    }

    /** Holding of one asset; for INR the amounts are paise. */
    record Holding(long available, long reserved) {
        long total() {
            return available + reserved;
        }
    }

    Placed place(Order order);

    void cancel(long orderId);

    List<OpenOrder> openOrders(String symbol);

    Map<String, Holding> balances();
}
