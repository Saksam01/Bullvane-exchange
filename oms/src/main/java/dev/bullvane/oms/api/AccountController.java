package dev.bullvane.oms.api;

import dev.bullvane.oms.api.Dtos.BalanceView;
import dev.bullvane.oms.api.Dtos.FillView;
import dev.bullvane.oms.api.Dtos.JournalView;
import dev.bullvane.oms.api.Dtos.PostingView;
import dev.bullvane.oms.api.Dtos.SymbolView;
import dev.bullvane.oms.auth.CurrentUser;
import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.common.Money;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read side: symbols, balances, fills and the user's own ledger journal. */
@RestController
class AccountController {

    private final JdbcClient db;

    AccountController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping("/v1/symbols")
    List<SymbolView> symbols() {
        return db.sql("SELECT symbol, name, ref_price_ticks, last_price_ticks, status, halt_reason, halted_until FROM symbols ORDER BY symbol")
                .query((rs, n) -> {
                    long last = rs.getLong(4);
                    boolean traded = !rs.wasNull();        // wasNull() refers to the column read just before it
                    return new SymbolView(rs.getString(1), rs.getString(2), Money.ticksToRupees(rs.getLong(3)),
                            traded ? Money.ticksToRupees(last) : null, rs.getString(5), rs.getString(6),
                            rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant());
                })
                .list();
    }

    @GetMapping("/v1/symbols/{symbol}")
    SymbolView symbol(@PathVariable String symbol) {
        return symbols().stream().filter(s -> s.symbol().equalsIgnoreCase(symbol)).findFirst()
                .orElseThrow(() -> ApiException.notFound("No such symbol: " + symbol));
    }

    @GetMapping("/v1/balances")
    List<BalanceView> balances(@AuthenticationPrincipal Jwt jwt) {
        Map<String, long[]> byAsset = new LinkedHashMap<>();
        db.sql("SELECT asset, kind, balance FROM accounts WHERE owner_id = ? ORDER BY asset <> 'INR', asset, kind")
                .param(CurrentUser.id(jwt))
                .query(rs -> {
                    long[] b = byAsset.computeIfAbsent(rs.getString(1), k -> new long[2]);
                    b["AVAILABLE".equals(rs.getString(2)) ? 0 : 1] = rs.getLong(3);
                });
        List<BalanceView> out = new ArrayList<>();
        byAsset.forEach((asset, b) -> {
            if (b[0] == 0 && b[1] == 0 && !Money.INR.equals(asset)) {
                return;
            }
            boolean cash = Money.INR.equals(asset);
            out.add(new BalanceView(asset, fmt(cash, b[0]), fmt(cash, b[1]), fmt(cash, b[0] + b[1])));
        });
        return out;
    }

    @GetMapping("/v1/fills")
    List<FillView> fills(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "100") int limit) {
        return db.sql("""
                        SELECT id, order_id, symbol, side, price_ticks, qty, fee, liquidity, trade_id, created_at
                        FROM fills WHERE user_id = ? ORDER BY id DESC LIMIT ?""")
                .params(CurrentUser.id(jwt), Math.clamp(limit, 1, 500))
                .query((rs, n) -> new FillView(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        Money.ticksToRupees(rs.getLong(5)), rs.getLong(6), Money.paiseToRupees(rs.getLong(7)),
                        rs.getString(8), rs.getLong(9), rs.getTimestamp(10).toInstant()))
                .list();
    }

    /**
     * The user's journal: every entry that touched one of their accounts, with all of its postings
     * (other parties are shown only as "counterparty" or "platform").
     */
    @GetMapping("/v1/ledger")
    List<JournalView> ledger(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "50") int limit) {
        long me = CurrentUser.id(jwt);
        Map<Long, JournalView> journals = new LinkedHashMap<>();
        db.sql("""
                        SELECT j.id, j.type, j.event_ref, j.order_id, j.description, j.created_at,
                               a.owner_id, a.kind, p.asset, p.amount
                        FROM (SELECT DISTINCT p.journal_id FROM postings p JOIN accounts a ON a.id = p.account_id
                              WHERE a.owner_id = ? ORDER BY p.journal_id DESC LIMIT ?) mine
                        JOIN journal j ON j.id = mine.journal_id
                        JOIN postings p ON p.journal_id = j.id
                        JOIN accounts a ON a.id = p.account_id
                        ORDER BY j.id DESC, p.asset, p.amount""")
                .params(me, Math.clamp(limit, 1, 200))
                .query(rs -> {
                    long id = rs.getLong(1);
                    JournalView j = journals.computeIfAbsent(id, k -> {
                        try {
                            long order = rs.getLong(4);
                            return new JournalView(id, rs.getString(2), rs.getString(3), rs.wasNull() ? null : order,
                                    rs.getString(5), rs.getTimestamp(6).toInstant(), new ArrayList<>());
                        } catch (java.sql.SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    });
                    long owner = rs.getLong(7);
                    boolean platform = rs.wasNull();
                    String kind = rs.getString(8).toLowerCase();
                    String who = platform ? "platform" : owner == me ? "you" : "counterparty";
                    String asset = rs.getString(9);
                    j.postings().add(new PostingView(who + ":" + kind, asset, fmt(Money.INR.equals(asset), rs.getLong(10))));
                });
        return List.copyOf(journals.values());
    }

    private static String fmt(boolean cash, long amount) {
        return cash ? Money.paiseToRupees(amount) : Long.toString(amount);
    }
}
