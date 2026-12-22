package dev.bullvane.oms.ledger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Double-entry postings. Every change to any balance goes through {@link #post}, and every
 * journal entry must sum to zero for each asset: money and shares move, they never appear or vanish.
 *
 * <p>Three layers of protection: this class checks the sums before writing; the database rejects
 * an unbalanced journal at commit (deferred trigger); and a {@code CHECK} constraint stops any
 * non-issuance balance from going below zero, whatever the application does.
 */
@Component
public class Ledger {

    public enum JournalType { MINT, ISSUE, RESERVE, RELEASE, TRADE }

    private final JdbcClient db;

    public Ledger(JdbcClient db) {
        this.db = db;
    }

    /**
     * Writes a journal entry and applies its postings.
     *
     * @param eventRef unique reference of the business event; posting the same reference twice is a no-op
     * @return {@code false} if a journal with this reference already exists
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean post(String eventRef, JournalType type, Long orderId, String description, List<Posting> postings) {
        Map<Long, Posting> byAccount = merge(postings);
        if (byAccount.isEmpty()) {
            throw new IllegalArgumentException("journal " + eventRef + " has no postings");
        }
        Map<String, Long> sums = new HashMap<>();
        for (Posting p : byAccount.values()) {
            sums.merge(p.asset(), p.amount(), Math::addExact);
        }
        sums.forEach((asset, sum) -> {
            if (sum != 0) {
                throw new IllegalStateException("journal " + eventRef + " is off by " + sum + " " + asset);
            }
        });

        Long journalId = db.sql("""
                        INSERT INTO journal (event_ref, type, order_id, description) VALUES (?, ?, ?, ?)
                        ON CONFLICT (event_ref) DO NOTHING RETURNING id""")
                .params(eventRef, type.name(), orderId, description)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (journalId == null) {
            return false;
        }
        // Three statements whatever the number of accounts (a trade touches up to eight): each statement is a
        // round trip, and row locks are held until commit, so fewer round trips means shorter lock waits for
        // everyone else. Accounts are locked in ascending id order first, so concurrent transactions take
        // row locks in the same order and cannot deadlock on each other.
        Long[] ids = byAccount.keySet().toArray(Long[]::new);
        Long[] amounts = byAccount.values().stream().map(Posting::amount).toArray(Long[]::new);
        String[] assets = byAccount.values().stream().map(Posting::asset).toArray(String[]::new);
        db.sql("SELECT id FROM accounts WHERE id = ANY(?::bigint[]) ORDER BY id FOR UPDATE").param(ids).query(Long.class).list();
        int updated = db.sql("""
                        UPDATE accounts a SET balance = a.balance + v.amount
                        FROM unnest(?::bigint[], ?::bigint[]) AS v(id, amount) WHERE a.id = v.id""")
                .params(ids, amounts).update();
        if (updated != ids.length) {
            throw new IllegalStateException("journal " + eventRef + ": " + (ids.length - updated) + " account(s) missing");
        }
        db.sql("""
                        INSERT INTO postings (journal_id, account_id, asset, amount)
                        SELECT ?, v.id, v.asset, v.amount FROM unnest(?::bigint[], ?::text[], ?::bigint[]) AS v(id, asset, amount)""")
                .params(journalId, ids, assets, amounts).update();
        return true;
    }

    /** Combines postings to the same account and drops any that net to zero. Sorted by account id. */
    private static Map<Long, Posting> merge(List<Posting> postings) {
        TreeMap<Long, Posting> merged = new TreeMap<>();
        for (Posting p : postings) {
            merged.merge(p.accountId(), p, (a, b) -> {
                if (!a.asset().equals(b.asset())) {
                    throw new IllegalArgumentException("account " + a.accountId() + " used with two assets");
                }
                return new Posting(a.accountId(), a.asset(), Math.addExact(a.amount(), b.amount()));
            });
        }
        merged.values().removeIf(p -> p.amount() == 0);
        return merged;
    }

    /** Convenience: move {@code amount} of {@code asset} from one account to another. */
    public static List<Posting> transfer(long from, long to, String asset, long amount) {
        List<Posting> list = new ArrayList<>(2);
        list.add(new Posting(from, asset, -amount));
        list.add(new Posting(to, asset, amount));
        return list;
    }
}
