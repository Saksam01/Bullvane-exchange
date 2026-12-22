package dev.bullvane.oms.exchange;

import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Checks, straight from the database, that no money or shares have appeared or vanished.
 * Cheap enough to run on demand from the system console and after every test.
 */
@Component
public class Invariants {

    public record Check(String name, boolean ok, String detail) {
    }

    public record Report(boolean ok, List<Check> checks) {
    }

    private final JdbcClient db;

    Invariants(JdbcClient db) {
        this.db = db;
    }

    public Report check() {
        List<Check> checks = new ArrayList<>();

        // 1. Every asset sums to zero across all accounts (issuance is negative by exactly what's in circulation).
        List<String> unbalanced = db.sql("SELECT asset || ' off by ' || SUM(balance) FROM accounts GROUP BY asset HAVING SUM(balance) <> 0")
                .query(String.class).list();
        checks.add(new Check("Every asset sums to zero", unbalanced.isEmpty(), String.join(", ", unbalanced)));

        // 2. Balances equal the sum of their postings (nothing was updated outside the ledger).
        long drift = db.sql("""
                        SELECT COUNT(*) FROM accounts a
                        LEFT JOIN (SELECT account_id, SUM(amount) s FROM postings GROUP BY account_id) p ON p.account_id = a.id
                        WHERE a.balance <> COALESCE(p.s, 0)""").query(Long.class).single();
        checks.add(new Check("Balances match their postings", drift == 0, drift + " accounts differ"));

        // 3. Every journal balances per asset.
        long badJournals = db.sql("SELECT COUNT(*) FROM (SELECT 1 FROM postings GROUP BY journal_id, asset HAVING SUM(amount) <> 0) x")
                .query(Long.class).single();
        checks.add(new Check("Every journal balances", badJournals == 0, badJournals + " unbalanced"));

        // 4. No negative balances outside issuance (also enforced by a CHECK constraint).
        long negative = db.sql("SELECT COUNT(*) FROM accounts WHERE balance < 0 AND kind <> 'ISSUANCE'").query(Long.class).single();
        checks.add(new Check("No negative balances", negative == 0, negative + " negative"));

        // 5. Reserved balances equal what open orders still hold.
        long reserveMismatch = db.sql("""
                        SELECT COUNT(*) FROM accounts a
                        LEFT JOIN (SELECT user_id, reserve_asset, SUM(reserved - consumed - released) held FROM orders
                                   GROUP BY user_id, reserve_asset) o ON o.user_id = a.owner_id AND o.reserve_asset = a.asset
                        WHERE a.kind = 'RESERVED' AND a.balance <> COALESCE(o.held, 0)""").query(Long.class).single();
        checks.add(new Check("Reserved equals open orders' holds", reserveMismatch == 0, reserveMismatch + " accounts differ"));

        // 6. Closed orders hold nothing.
        long leaked = db.sql("""
                        SELECT COUNT(*) FROM orders WHERE status IN ('FILLED', 'CANCELLED', 'REJECTED')
                        AND reserved - consumed - released <> 0""").query(Long.class).single();
        checks.add(new Check("Closed orders hold no reservation", leaked == 0, leaked + " orders"));

        // 7. Buy and sell fills match trade for trade.
        long unmatched = db.sql("""
                        SELECT COUNT(*) FROM (SELECT symbol, trade_id FROM fills GROUP BY symbol, trade_id
                        HAVING COUNT(*) <> 2 OR SUM(CASE side WHEN 'BUY' THEN qty ELSE -qty END) <> 0) x""").query(Long.class).single();
        checks.add(new Check("Every trade has a matching buy and sell", unmatched == 0, unmatched + " trades"));

        return new Report(checks.stream().allMatch(Check::ok), checks);
    }
}
