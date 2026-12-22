package dev.bullvane.bots;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Counters for one bot, written by its thread and read by the status API. */
final class BotStats {

    final AtomicLong orders = new AtomicLong();
    final AtomicLong accepted = new AtomicLong();
    final AtomicLong cancels = new AtomicLong();
    final AtomicLong errors = new AtomicLong();
    final AtomicLong placeNanos = new AtomicLong();
    final Map<String, AtomicLong> rejects = new ConcurrentHashMap<>();
    volatile String lastError;
    volatile Long pnlPaise;
    volatile Map<String, Long> start;                  // holdings (paise for INR) at the first valuation

    void rejected(String code) {
        rejects.computeIfAbsent(code, k -> new AtomicLong()).incrementAndGet();
    }

    Map<String, Long> rejectsView() {
        Map<String, Long> m = new TreeMap<>();
        rejects.forEach((k, v) -> m.put(k, v.get()));
        return m;
    }
}
