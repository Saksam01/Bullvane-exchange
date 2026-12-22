package dev.bullvane.oms.ledger;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Finds ledger accounts, creating them on first use. An account's id never changes and accounts are never
 * deleted, so ids are cached: settling one trade looks up to eight of them, and each lookup would otherwise
 * be a database round trip made while holding row locks. An id is cached only once the transaction that saw
 * it has committed, so an account created by a transaction that then rolled back is never cached.
 */
@Repository
public class Accounts {

    private record Key(Long owner, String asset, AccountKind kind) {
    }

    private final JdbcClient db;
    private final Map<Key, Long> ids = new ConcurrentHashMap<>();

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
        Key key = new Key(owner, asset, kind);
        Long cached = ids.get(key);
        if (cached != null) {
            return cached;
        }
        long id = find(owner, asset, kind).orElseGet(() -> {
            db.sql("INSERT INTO accounts (owner_id, asset, kind) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(owner, asset, kind.name())
                    .update();
            return find(owner, asset, kind).orElseThrow();
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    ids.put(key, id);
                }
            });
        } else {
            ids.put(key, id);                              // auto-commit: the row is already committed
        }
        return id;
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
