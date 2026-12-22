package dev.bullvane.engine;

/**
 * All resting orders at one price on one side, oldest first. The FIFO order of
 * this list is what gives time priority.
 */
final class PriceLevel {

    final long price;
    Order head;
    Order tail;
    long totalQty;
    int orderCount;

    PriceLevel(long price) {
        this.price = price;
    }

    void append(Order order) {
        order.level = this;
        order.prev = tail;
        order.next = null;
        if (tail == null) {
            head = order;
        } else {
            tail.next = order;
        }
        tail = order;
        totalQty += order.remaining;
        orderCount++;
    }

    /** Unlinks the order. The caller adjusts {@link #totalQty} for any quantity it already filled. */
    void remove(Order order) {
        if (order.prev == null) {
            head = order.next;
        } else {
            order.prev.next = order.next;
        }
        if (order.next == null) {
            tail = order.prev;
        } else {
            order.next.prev = order.prev;
        }
        totalQty -= order.remaining;
        orderCount--;
        order.prev = null;
        order.next = null;
        order.level = null;
    }

    boolean isEmpty() {
        return head == null;
    }
}
