package dev.bullvane.oms.orders;

import dev.bullvane.oms.api.Dtos.ErrorBody;
import dev.bullvane.oms.api.Dtos.OrderView;
import dev.bullvane.oms.api.Dtos.PlaceOrderRequest;
import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.common.Money;
import dev.bullvane.oms.common.Retry;
import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.oms.exchange.CommandBus;
import dev.bullvane.oms.ledger.AccountKind;
import dev.bullvane.oms.ledger.Accounts;
import dev.bullvane.oms.ledger.Ledger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Places and cancels orders.
 *
 * <p>Placing an order is one database transaction:
 * <ol>
 *   <li>claim the {@code Idempotency-Key} (a concurrent duplicate waits here, then reads our answer);</li>
 *   <li>risk checks: symbol trading, tick size, price band, order value;</li>
 *   <li>lock the user's balance and reserve the cash (BUY) or shares (SELL) in the ledger;</li>
 *   <li>take the next command sequence number for the symbol;</li>
 *   <li>write the order and the engine command (outbox) together, so there is no dual write.</li>
 * </ol>
 * If anything fails, nothing is written. Business rejections (insufficient funds, price band) are
 * stored against the idempotency key so a retry gets the same answer.
 */
@Service
public class OrderService {

    public record Result(int status, String body) {
    }

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Accounts accounts;
    private final Ledger ledger;
    private final JsonMapper json;
    private final CommandBus relay;
    private final BullvaneProperties.Risk risk;
    private final int takerBps;
    private final MeterRegistry metrics;
    private final Timer placeTimer;

    public OrderService(JdbcClient db, TransactionTemplate tx, Accounts accounts, Ledger ledger, JsonMapper json,
                        CommandBus relay, BullvaneProperties props, MeterRegistry metrics) {
        this.metrics = metrics;
        this.placeTimer = Timer.builder("oms.order.place").description("POST /v1/orders, whole transaction")
                .publishPercentileHistogram().register(metrics);
        this.db = db;
        this.tx = tx;
        this.accounts = accounts;
        this.ledger = ledger;
        this.json = json;
        this.relay = relay;
        this.risk = props.risk();
        this.takerBps = Math.max(props.fees().takerBps(), props.fees().makerBps());
    }

    public Result place(long userId, String idempotencyKey, PlaceOrderRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw ApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED", "Send an Idempotency-Key header of 1 to 64 characters");
        }
        String requestHash = sha256(json.writeValueAsString(request));
        Timer.Sample sample = Timer.start(metrics);
        Result r = Retry.transient_(() -> tx.execute(status -> placeInTransaction(userId, idempotencyKey, requestHash, request)));
        sample.stop(placeTimer);
        metrics.counter("oms.orders", "result", r.status() == 201 ? "accepted" : resultCode(r.body())).increment();
        return r;
    }

    private Result placeInTransaction(long userId, String key, String requestHash, PlaceOrderRequest req) {
        int claimed = db.sql("""
                        INSERT INTO idempotency_keys (user_id, key, request_hash, status_code, response_body)
                        VALUES (?, ?, ?, 0, '') ON CONFLICT DO NOTHING""")
                .params(userId, key, requestHash)
                .update();
        if (claimed == 0) {
            return db.sql("SELECT request_hash, status_code, response_body FROM idempotency_keys WHERE user_id = ? AND key = ?")
                    .params(userId, key)
                    .query((rs, n) -> {
                        if (!rs.getString(1).equals(requestHash)) {
                            throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                                    "This Idempotency-Key was already used for a different request");
                        }
                        return new Result(rs.getInt(2), rs.getString(3));
                    })
                    .single();
        }

        Result result;
        try {
            OrderView order = createOrder(userId, req);
            result = new Result(HttpStatus.CREATED.value(), json.writeValueAsString(order));
        } catch (ApiException e) {
            if (e.status() != HttpStatus.UNPROCESSABLE_CONTENT) {
                throw e;
            }
            result = new Result(e.status().value(), json.writeValueAsString(
                    new ErrorBody(new ErrorBody.Error(e.code(), e.getMessage()))));
        }
        db.sql("UPDATE idempotency_keys SET status_code = ?, response_body = ? WHERE user_id = ? AND key = ?")
                .params(result.status(), result.body(), userId, key)
                .update();
        return result;
    }

    private OrderView createOrder(long userId, PlaceOrderRequest req) {
        String symbol = req.symbol().trim().toUpperCase(Locale.ROOT);
        record Listing(long refTicks, String status) {
        }
        Listing listing = db.sql("SELECT COALESCE(last_price_ticks, ref_price_ticks), status FROM symbols WHERE symbol = ?")
                .param(symbol)
                .query((rs, n) -> new Listing(rs.getLong(1), rs.getString(2)))
                .optional()
                .orElseThrow(() -> ApiException.unprocessable("UNKNOWN_SYMBOL", "No such symbol: " + symbol));
        if (!"TRADING".equals(listing.status())) {
            throw ApiException.unprocessable("SYMBOL_HALTED", symbol + " is halted");
        }

        boolean buy = "BUY".equals(req.side());
        boolean market = "MARKET".equals(req.type());
        String tif = req.tif() != null ? req.tif() : (market ? "IOC" : "GTC");
        long ref = listing.refTicks();
        long priceTicks;
        if (market) {
            if (req.price() != null) {
                throw ApiException.unprocessable("INVALID_PRICE", "MARKET orders take no price");
            }
            if ("GTC".equals(tif)) {
                throw ApiException.unprocessable("INVALID_TIME_IN_FORCE", "MARKET orders must be IOC or FOK");
            }
            // Market protection: the engine gets an IOC/FOK limit a few percent through the reference
            // price. That bounds what a buyer must reserve and stops a sell from hitting a stub quote.
            priceTicks = buy
                    ? ceilDiv(ref * (10_000L + risk.marketProtectionBps()), 10_000L)
                    : Math.max(1, ref * (10_000L - risk.marketProtectionBps()) / 10_000L);
        } else {
            if (req.price() == null) {
                throw ApiException.unprocessable("INVALID_PRICE", "LIMIT orders need a price");
            }
            try {
                priceTicks = Money.rupeesToTicks(req.price());
            } catch (IllegalArgumentException | ArithmeticException e) {
                throw ApiException.unprocessable("INVALID_PRICE", "Price must be positive and a multiple of 0.05");
            }
            if (priceTicks <= 0) {
                throw ApiException.unprocessable("INVALID_PRICE", "Price must be positive");
            }
            if (Math.abs(priceTicks - ref) * 10_000L > (long) risk.priceBandBps() * ref) {
                throw ApiException.unprocessable("PRICE_OUTSIDE_BAND", "Limit price must be within "
                        + risk.priceBandBps() / 100.0 + "% of the reference price " + Money.ticksToRupees(ref));
            }
        }

        long notional = Money.notional(priceTicks, req.qty());
        if (notional > risk.maxOrderValuePaise()) {
            throw ApiException.unprocessable("ORDER_TOO_LARGE", "Order value exceeds " + Money.paiseToRupees(risk.maxOrderValuePaise()));
        }
        String asset = buy ? Money.INR : symbol;
        // A buy reserves its worst case: the limit price plus the highest fee. Fees round down,
        // so the fees on partial fills can never add up to more than this.
        long reserve = buy ? notional + Money.fee(notional, takerBps) : req.qty();

        long available = accounts.userAccount(userId, asset, AccountKind.AVAILABLE);
        long reserved = accounts.userAccount(userId, asset, AccountKind.RESERVED);
        long balance = lockAndRead(available, reserved);
        if (balance < reserve) {
            throw buy
                    ? ApiException.unprocessable("INSUFFICIENT_FUNDS", "This order needs " + Money.paiseToRupees(reserve)
                    + " and " + Money.paiseToRupees(balance) + " is available")
                    : ApiException.unprocessable("INSUFFICIENT_SHARES", "You have " + balance + " " + symbol + " available to sell");
        }

        long seq = nextSeq(symbol);
        OrderView order = db.sql("INSERT INTO orders (user_id, symbol, seq, side, type, tif, price_ticks, qty, status, reserve_asset, reserved) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_NEW', ?, ?) RETURNING " + OrderViews.COLUMNS)
                .params(userId, symbol, seq, req.side(), req.type(), tif, priceTicks, req.qty(), asset, reserve)
                .query(OrderViews.MAPPER)
                .single();
        ledger.post("reserve:" + order.id(), Ledger.JournalType.RESERVE, order.id(),
                "Reserve for " + req.side() + " " + req.qty() + " " + symbol,
                Ledger.transfer(available, reserved, asset, reserve));
        db.sql("INSERT INTO outbox (symbol, seq, command, order_id, user_id, side, tif, price_ticks, qty) VALUES (?, ?, 'NEW_ORDER', ?, ?, ?, ?, ?, ?)")
                .params(symbol, seq, order.id(), userId, req.side(), tif, priceTicks, req.qty())
                .update();
        wakeRelayAfterCommit();
        return order;
    }

    /**
     * Requests a cancel. The engine decides: the order may already be filled. Idempotent: only the first
     * request for an order sends a CANCEL command (the conditional UPDATE makes that atomic); later ones
     * return the order as it is.
     */
    public OrderView cancel(long userId, long orderId) {
        return Retry.transient_(() -> tx.execute(status -> {
            int marked = db.sql("""
                            UPDATE orders SET cancel_requested_at = now(), updated_at = now()
                            WHERE id = ? AND user_id = ? AND cancel_requested_at IS NULL
                              AND status IN ('PENDING_NEW', 'NEW', 'PARTIALLY_FILLED')""")
                    .params(orderId, userId).update();
            OrderView order = get(userId, orderId);
            if (marked == 0) {
                if (order.cancelRequested() && OPEN.contains(order.status())) {
                    return order;                          // already on its way to the engine
                }
                throw ApiException.unprocessable("ORDER_NOT_OPEN", "Order " + orderId + " is " + order.status());
            }
            long seq = nextSeq(order.symbol());
            db.sql("INSERT INTO outbox (symbol, seq, command, order_id, user_id) VALUES (?, ?, 'CANCEL', ?, ?)")
                    .params(order.symbol(), seq, orderId, userId)
                    .update();
            wakeRelayAfterCommit();
            return order;
        }));
    }

    private static final List<String> OPEN = List.of("PENDING_NEW", "NEW", "PARTIALLY_FILLED");

    public OrderView get(long userId, long orderId) {
        return db.sql("SELECT " + OrderViews.COLUMNS + " FROM orders WHERE id = ? AND user_id = ?")
                .params(orderId, userId)
                .query(OrderViews.MAPPER)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Order " + orderId + " not found"));
    }

    public List<OrderView> list(long userId, boolean openOnly, String symbol, int limit) {
        String where = (openOnly ? " AND status IN ('PENDING_NEW', 'NEW', 'PARTIALLY_FILLED')" : "")
                + (symbol == null ? "" : " AND symbol = ?");
        List<Object> params = new java.util.ArrayList<>(List.of(userId));
        if (symbol != null) {
            params.add(symbol.toUpperCase(Locale.ROOT));
        }
        params.add(limit);
        return db.sql("SELECT " + OrderViews.COLUMNS + " FROM orders WHERE user_id = ?" + where + " ORDER BY id DESC LIMIT ?")
                .params(params)
                .query(OrderViews.MAPPER)
                .list();
    }

    /**
     * Next command sequence for the symbol. The row stays locked until this transaction commits,
     * so sequence numbers commit in order and the relay never sees seq n+1 before seq n.
     */
    private long nextSeq(String symbol) {
        return db.sql("UPDATE symbol_sequences SET next_seq = next_seq + 1 WHERE symbol = ? RETURNING next_seq - 1")
                .param(symbol)
                .query(Long.class)
                .single();
    }

    /** Locks both accounts in id order (the same order the ledger uses) and returns the available balance. */
    private long lockAndRead(long availableId, long reservedId) {
        List<long[]> rows = db.sql("SELECT id, balance FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE")
                .params(availableId, reservedId)
                .query((rs, n) -> new long[]{rs.getLong(1), rs.getLong(2)})
                .list();
        return rows.stream().filter(r -> r[0] == availableId).findFirst().orElseThrow()[1];
    }

    private void wakeRelayAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                relay.wake();
            }
        });
    }

    private static String resultCode(String body) {
        int i = body.indexOf("\"code\":\"");
        return i < 0 ? "other" : body.substring(i + 8, body.indexOf('"', i + 8));
    }

    private static long ceilDiv(long a, long b) {
        return -Math.floorDiv(-a, b);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
