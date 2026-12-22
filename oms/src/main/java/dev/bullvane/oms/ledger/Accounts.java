package dev.bullvane.oms.ledger;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Finds ledger accounts, creating them on first use. */
@Repository
public class Accounts {

    private final JdbcClient db;

    public Accounts(JdbcClient db) {
        this.db = db;
    }

    /** Id of the user's account for this asset and kind, created if missing. */
    public long userAccount(long userId, String asset, AccountKind kind) {
        return getOrCreate(userId, asset, kind);
    }

    public long platformAccount(String asset, AccountKind kind) {
        return getOrCreate(null, asset, kind);
    }

    private long getOrCreate(Long owner, String asset, AccountKind kind) {
        Optional<Long> existing = find(owner, asset, kind);
        if (existing.isPresent()) {
            return existing.get();
        }
        db.sql("INSERT INTO accounts (owner_id, asset, kind) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .params(owner, asset, kind.name())
                .update();
        return find(owner, asset, kind).orElseThrow();
    }

    private Optional<Long> find(Long owner, String asset, AccountKind kind) {
        return db.sql("SELECT id FROM accounts WHERE owner_id IS NOT DISTINCT FROM ? AND asset = ? AND kind = ?")
                .params(owner, asset, kind.name())
                .query(Long.class)
                .optional();
    }

    /** Balance read with a row lock, so a check-then-post sequence can't race. */
    public long lockBalance(long accountId) {
        return db.sql("SELECT balance FROM accounts WHERE id = ? FOR UPDATE").param(accountId).query(Long.class).single();
    }

    public long balance(long accountId) {
        return db.sql("SELECT balance FROM accounts WHERE id = ?").param(accountId).query(Long.class).single();
    }
}
