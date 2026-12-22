package dev.bullvane.oms.exchange;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gauges read from the database: how far publishing and settlement are behind, and whether every money
 * invariant holds (checked every 15 seconds, so a dashboard can show it live).
 */
@Component
class OmsMetrics {

    private final JdbcClient db;
    private final Invariants invariants;
    private final MeterRegistry metrics;
    private final AtomicInteger invariantsOk = new AtomicInteger(1);
    private final Map<String, AtomicInteger> checks = new ConcurrentHashMap<>();

    OmsMetrics(JdbcClient db, Invariants invariants, MeterRegistry metrics) {
        this.db = db;
        this.invariants = invariants;
        this.metrics = metrics;
        Gauge.builder("oms.outbox.unpublished", this, m -> m.count("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL"))
                .description("committed commands not yet on Kafka").register(metrics);
        Gauge.builder("oms.settlement.behind", this, m -> m.count("""
                        SELECT COALESCE(SUM(s.next_seq - 1 - p.applied_seq), 0)
                        FROM symbol_sequences s JOIN settlement_progress p USING (symbol)"""))
                .description("commands accepted but not yet settled, all symbols").register(metrics);
        Gauge.builder("oms.symbols.halted", this, m -> m.count("SELECT COUNT(*) FROM symbols WHERE status = 'HALTED'"))
                .description("symbols halted right now, by circuit breaker or admin").register(metrics);
        Gauge.builder("oms.invariants.ok", invariantsOk, AtomicInteger::get)
                .description("1 when every ledger invariant holds").register(metrics);
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 5_000)
    void checkInvariants() {
        Invariants.Report r = invariants.check();
        invariantsOk.set(r.ok() ? 1 : 0);
        for (Invariants.Check c : r.checks()) {
            checks.computeIfAbsent(c.name(), name -> {
                AtomicInteger v = new AtomicInteger(1);
                Gauge.builder("oms.invariant", v, AtomicInteger::get).tag("check", name).register(metrics);
                return v;
            }).set(c.ok() ? 1 : 0);
        }
    }

    private double count(String sql) {
        try {
            return db.sql(sql).query(Long.class).single();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
