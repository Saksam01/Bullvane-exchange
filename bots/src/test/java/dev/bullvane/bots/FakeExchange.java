package dev.bullvane.bots;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Records what a bot does. Limit GTC orders rest until cancelled; everything else is accepted and gone. */
final class FakeExchange implements Exchange {

    final List<Order> placed = new ArrayList<>();
    final List<Long> cancelled = new ArrayList<>();
    final Map<Long, OpenOrder> open = new HashMap<>();
    final Map<String, Holding> balances = new HashMap<>();
    private long nextId = 1;

    @Override
    public Placed place(Order o) {
        placed.add(o);
        long id = nextId++;
        if ("LIMIT".equals(o.type()) && "GTC".equals(o.tif())) {
            open.put(id, new OpenOrder(id, o.symbol(), o.side(), o.priceTicks(), o.qty()));
        }
        return new Placed(id, null);
    }

    @Override
    public void cancel(long orderId) {
        cancelled.add(orderId);
        open.remove(orderId);
    }

    @Override
    public List<OpenOrder> openOrders(String symbol) {
        return open.values().stream().filter(o -> o.symbol().equals(symbol))
                .sorted((a, b) -> Long.compare(b.id(), a.id())).toList();     // newest first, like the API
    }

    @Override
    public Map<String, Holding> balances() {
        return balances;
    }
}
