package dev.bullvane.oms.exchange;

import dev.bullvane.engine.HaltReason;
import dev.bullvane.engine.Side;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import dev.bullvane.protocol.EngineEvent;
import dev.bullvane.oms.common.Money;
import dev.bullvane.oms.common.Retry;
import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.oms.ledger.AccountKind;
import dev.bullvane.oms.ledger.Accounts;
import dev.bullvane.oms.ledger.Ledger;
import dev.bullvane.oms.ledger.Posting;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies the engine's events for one command to the database: order states, fills and ledger
 * postings, all in one transaction together with the symbol's settled sequence number.
 *
 * <p>Exactly once: a command whose sequence is at or below {@code settlement_progress.applied_seq}
 * is skipped, and every journal has a unique {@code event_ref} as a second guard.
 */
@Component
class Settlement {

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Accounts accounts;
    private final Ledger ledger;
    private final int takerBps;
    private final int makerBps;

    private final MeterRegistry metrics;
    private final int haltSeconds;
    private final Timer ackTimer;
    private final Timer batchTimer;
    private final Counter trades;
    private final Counter commands;

    Settlement(JdbcClient db, TransactionTemplate tx, Accounts accounts, Ledger ledger, BullvaneProperties props,
               MeterRegistry metrics) {
        // Order committed -> through outbox, log and engine -> acceptance settled. The latency a trader feels.
        this.metrics = metrics;
        this.haltSeconds = props.breaker().haltSeconds();
        this.ackTimer = Timer.builder("oms.order.ack").description("order committed until the engine's acceptance is settled")
                .publishPercentileHistogram().register(metrics);
        this.batchTimer = Timer.builder("oms.settlement.batch").publishPercentileHistogram().register(metrics);
        this.trades = metrics.counter("oms.trades");
        this.commands = metrics.counter("oms.settlement.commands");
        this.db = db;
        this.tx = tx;
        this.accounts = accounts;
        this.ledger = ledger;
        this.takerBps = props.fees().takerBps();
        this.makerBps = props.fees().makerBps();
    }

    long appliedSeq(String symbol) {
        return db.sql("SELECT applied_seq FROM settlement_progress WHERE symbol = ?").param(symbol).query(Long.class).single();
    }

    /** The engine's events for one command. */
    record Settled(long seq, List<EngineEvent> events) {
    }

    /**
     * Settles a batch of consecutive commands in one transaction (group commit: one disk flush for
     * the whole batch instead of one per command). Commands at or below the settled sequence are skipped.
     *
     * @return how many commands were applied
     */
    int apply(String symbol, List<Settled> batch) {
        return applyAll(Map.of(symbol, batch));
    }

    /**
     * Settles batches for several symbols in <b>one</b> transaction: one disk flush for everything one poll
     * of the events topic returned. Symbols are locked in name order, so two callers can never deadlock.
     *
     * <p>Every user account the batch can touch is locked up front, in one statement, in ascending id order.
     * Locking them trade by trade instead would hold the first trade's accounts while waiting for the next
     * trade's, which is not one global order: an order being placed meanwhile, holding one of the next
     * trade's accounts and waiting for one of the first's, deadlocks with settlement (the chaos test found
     * exactly this). Placement locks only its owner's two accounts and never a platform account, so once
     * settlement holds all its user accounts no cycle with it is possible.
     */
    int applyAll(Map<String, List<Settled>> batches) {
        if (batches.values().stream().allMatch(List::isEmpty)) {
            return 0;
        }
        Timer.Sample sample = Timer.start();
        Integer applied = Retry.transient_(() -> tx.execute(status -> {
            lockAccountsOf(batches);
            int n = 0;
            for (Map.Entry<String, List<Settled>> e : new java.util.TreeMap<>(batches).entrySet()) {
                n += applyIn(e.getKey(), e.getValue());
            }
            return n;
        }));
        sample.stop(batchTimer);
        commands.increment(applied == null ? 0 : applied);
        return applied == null ? 0 : applied;
    }

    /** Locks, in ascending id order, every account owned by a user whose order the batch settles. */
    private void lockAccountsOf(Map<String, List<Settled>> batches) {
        java.util.Set<Long> users = new java.util.HashSet<>();
        java.util.Set<Long> orderIds = new java.util.HashSet<>();
        for (List<Settled> batch : batches.values()) {
            for (Settled c : batch) {
                for (EngineEvent e : c.events()) {
                    switch (e) {
                        case EngineEvent.Trade t -> {
                            users.add(t.makerUserId());
                            users.add(t.takerUserId());
                        }
                        case EngineEvent.Rejected r -> orderIds.add(r.orderId());
                        case EngineEvent.Cancelled x -> orderIds.add(x.orderId());
                        default -> {
                            // no account moves
                        }
                    }
                }
            }
        }
        if (users.isEmpty() && orderIds.isEmpty()) {
            return;
        }
        db.sql("""
                        SELECT id FROM accounts
                        WHERE owner_id = ANY(?::bigint[]) OR owner_id IN (SELECT user_id FROM orders WHERE id = ANY(?::bigint[]))
                        ORDER BY id FOR UPDATE""")
                .params(users.toArray(Long[]::new), orderIds.toArray(Long[]::new))
                .query(Long.class).list();
    }

    /** Applies one symbol's batch inside the caller's transaction. */
    private int applyIn(String symbol, List<Settled> batch) {
        if (batch.isEmpty()) {
            return 0;
        }
        long settled = db.sql("SELECT applied_seq FROM settlement_progress WHERE symbol = ? FOR UPDATE")
                .param(symbol).query(Long.class).single();
        int n = 0;
        long last = settled;
        for (Settled c : batch) {
            if (c.seq() <= settled) {
                continue;
            }
            for (EngineEvent e : c.events()) {
                switch (e) {
                    case EngineEvent.Accepted a -> db.sql("""
                                    UPDATE orders SET status = 'NEW', updated_at = now() WHERE id = ? AND status = 'PENDING_NEW'
                                    RETURNING (EXTRACT(EPOCH FROM clock_timestamp() - created_at) * 1000000)::bigint""")
                            .param(a.orderId()).query(Long.class).optional()
                            .ifPresent(micros -> ackTimer.record(micros, java.util.concurrent.TimeUnit.MICROSECONDS));
                    case EngineEvent.Rejected r -> close(r.orderId(), "REJECTED", r.reason().name());
                    case EngineEvent.Trade t -> {
                        trade(symbol, t);
                        trades.increment();
                    }
                    case EngineEvent.Cancelled x -> close(x.orderId(), "CANCELLED", x.reason().name());
                    case EngineEvent.CancelRejected cr -> {
                        // The order filled or was cancelled before the cancel arrived. Nothing to undo.
                    }
                    case EngineEvent.Halted h -> {
                        // A price-band halt resumes by itself after haltSeconds; a manual one waits for an admin.
                        db.sql("""
                                        UPDATE symbols SET status = 'HALTED', halt_reason = ?, halted_at = now(),
                                               halted_until = CASE WHEN ? THEN now() + make_interval(secs => ?) END
                                        WHERE symbol = ?""")
                                .params(h.reason().name(), h.reason() == HaltReason.PRICE_BAND, haltSeconds, symbol)
                                .update();
                        metrics.counter("oms.halts", "reason", h.reason().name()).increment();
                    }
                    case EngineEvent.Resumed r -> db.sql("""
                                    UPDATE symbols SET status = 'TRADING', halt_reason = NULL, halted_at = NULL, halted_until = NULL
                                    WHERE symbol = ?""")
                            .param(symbol).update();
                }
            }
            last = c.seq();
            n++;
        }
        if (n > 0) {
            db.sql("UPDATE settlement_progress SET applied_seq = ? WHERE symbol = ?").params(last, symbol).update();
            db.sql("UPDATE outbox SET published_at = now() WHERE symbol = ? AND seq > ? AND seq <= ?")
                    .params(symbol, settled, last).update();
        }
        return n;
    }

    private void trade(String symbol, EngineEvent.Trade t) {
        boolean takerBuys = t.takerSide() == Side.BUY;
        long buyOrder = takerBuys ? t.takerOrderId() : t.makerOrderId();
        long sellOrder = takerBuys ? t.makerOrderId() : t.takerOrderId();
        long buyer = takerBuys ? t.takerUserId() : t.makerUserId();
        long seller = takerBuys ? t.makerUserId() : t.takerUserId();
        int buyerBps = takerBuys ? takerBps : makerBps;
        int sellerBps = takerBuys ? makerBps : takerBps;

        long notional = Money.notional(t.price(), t.qty());
        long buyerFee = Money.fee(notional, buyerBps);
        long sellerFee = Money.fee(notional, sellerBps);

        List<Posting> postings = List.of(
                // cash: buyer's reservation pays the seller and the fees
                new Posting(accounts.userAccount(buyer, Money.INR, AccountKind.RESERVED), Money.INR, -(notional + buyerFee)),
                new Posting(accounts.userAccount(seller, Money.INR, AccountKind.AVAILABLE), Money.INR, notional - sellerFee),
                new Posting(accounts.platformAccount(Money.INR, AccountKind.FEES), Money.INR, buyerFee + sellerFee),
                // shares: seller's reservation goes to the buyer
                new Posting(accounts.userAccount(seller, symbol, AccountKind.RESERVED), symbol, -t.qty()),
                new Posting(accounts.userAccount(buyer, symbol, AccountKind.AVAILABLE), symbol, t.qty()));
        ledger.post("trade:" + symbol + ":" + t.tradeId(), Ledger.JournalType.TRADE, t.takerOrderId(),
                "Trade " + t.tradeId() + ": " + t.qty() + " " + symbol + " @ " + Money.ticksToRupees(t.price())
                        + " (buyer " + buyer + ", seller " + seller + ")",
                postings);

        fill(buyOrder, buyer, symbol, t, "BUY", buyerFee, notional + buyerFee, takerBuys);
        fill(sellOrder, seller, symbol, t, "SELL", sellerFee, t.qty(), !takerBuys);
        db.sql("UPDATE symbols SET last_price_ticks = ? WHERE symbol = ?").params(t.price(), symbol).update();
    }

    private void fill(long orderId, long userId, String symbol, EngineEvent.Trade t, String side, long fee,
                      long consumed, boolean taker) {
        db.sql("""
                        INSERT INTO fills (order_id, user_id, symbol, trade_id, side, price_ticks, qty, fee, liquidity)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(orderId, userId, symbol, t.tradeId(), side, t.price(), t.qty(), fee, taker ? "TAKER" : "MAKER")
                .update();
        boolean filled = db.sql("""
                        UPDATE orders SET filled_qty = filled_qty + ?, notional = notional + ?, consumed = consumed + ?,
                               status = CASE WHEN filled_qty + ? = qty THEN 'FILLED' ELSE 'PARTIALLY_FILLED' END,
                               updated_at = now()
                        WHERE id = ? RETURNING status""")
                .params(t.qty(), Money.notional(t.price(), t.qty()), consumed, t.qty(), orderId)
                .query(String.class).single().equals("FILLED");
        if (filled) {
            releaseRest(orderId);    // e.g. a buy that traded below its limit keeps the difference
        }
    }

    private void close(long orderId, String status, String reason) {
        db.sql("UPDATE orders SET status = ?, reason = ?, updated_at = now() WHERE id = ? AND status <> 'FILLED'")
                .params(status, reason, orderId).update();
        releaseRest(orderId);
    }

    /** Returns whatever the order still holds in reserve to the owner's available balance. */
    private void releaseRest(long orderId) {
        record Hold(long userId, String asset, long left) {
        }
        Hold h = db.sql("SELECT user_id, reserve_asset, reserved - consumed - released FROM orders WHERE id = ? FOR UPDATE")
                .param(orderId)
                .query((rs, n) -> new Hold(rs.getLong(1), rs.getString(2), rs.getLong(3)))
                .single();
        if (h.left() <= 0) {
            return;
        }
        long reserved = accounts.userAccount(h.userId(), h.asset(), AccountKind.RESERVED);
        long available = accounts.userAccount(h.userId(), h.asset(), AccountKind.AVAILABLE);
        ledger.post("release:" + orderId, Ledger.JournalType.RELEASE, orderId,
                "Release unused reservation of order " + orderId,
                Ledger.transfer(reserved, available, h.asset(), h.left()));
        db.sql("UPDATE orders SET released = released + ? WHERE id = ?").params(h.left(), orderId).update();
    }
}
