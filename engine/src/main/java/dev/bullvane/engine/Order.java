package dev.bullvane.engine;

/**
 * A resting order. It is also a node of its price level's doubly linked list,
 * so removing it on cancel is O(1) once it has been found by id.
 */
final class Order {

    final long id;
    final long accountId;
    final Side side;
    final long price;
    long remaining;

    PriceLevel level;
    Order prev;
    Order next;

    Order(long id, long accountId, Side side, long price, long remaining) {
        this.id = id;
        this.accountId = accountId;
        this.side = side;
        this.price = price;
        this.remaining = remaining;
    }
}
