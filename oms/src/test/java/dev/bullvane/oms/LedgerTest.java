package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.oms.ledger.AccountKind;
import dev.bullvane.oms.ledger.Accounts;
import dev.bullvane.oms.ledger.Ledger;
import dev.bullvane.oms.ledger.Posting;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

/** The ledger's guarantees, including the ones the database enforces on its own. */
class LedgerTest extends IntegrationTest {

    @Autowired
    Ledger ledger;
    @Autowired
    Accounts accounts;
    @Autowired
    TransactionTemplate tx;

    @Test
    void anAccountCreatedInARolledBackTransactionIsNotRemembered() {
        Trader t = signup();
        long[] seen = new long[1];
        tx.executeWithoutResult(s -> {
            seen[0] = accounts.userAccount(t.id(), "WIPRO", AccountKind.RESERVED);  // created here...
            s.setRollbackOnly();                                                     // ...then rolled back
        });
        long id = accounts.userAccount(t.id(), "WIPRO", AccountKind.RESERVED);
        assertNotEquals(seen[0], id, "a fresh account, not the rolled-back id");
        assertEquals(1L, db.sql("SELECT COUNT(*) FROM accounts WHERE id = ?").param(id).query(Long.class).single());
        assertEquals(id, accounts.userAccount(t.id(), "WIPRO", AccountKind.RESERVED), "stable once committed");
    }

    @Test
    void anUnbalancedJournalIsRefusedByTheApplication() {
        Trader t = signup();
        long a = accounts.userAccount(t.id(), "INR", AccountKind.AVAILABLE);
        long r = accounts.userAccount(t.id(), "INR", AccountKind.RESERVED);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> ledger.post("bad:" + t.id(),
                Ledger.JournalType.RESERVE, null, "unbalanced", List.of(new Posting(a, "INR", -100), new Posting(r, "INR", 99)))));
    }

    @Test
    void anUnbalancedJournalIsRefusedByTheDatabaseEvenIfTheAppIsBypassed() {
        Trader t = signup();
        long a = accounts.userAccount(t.id(), "INR", AccountKind.AVAILABLE);
        assertThrows(DataIntegrityViolationException.class, () -> tx.executeWithoutResult(s -> {
            long j = db.sql("INSERT INTO journal (event_ref, type, description) VALUES (?, 'RESERVE', 'raw') RETURNING id")
                    .param("raw:" + t.id()).query(Long.class).single();
            db.sql("INSERT INTO postings (journal_id, account_id, asset, amount) VALUES (?, ?, 'INR', 500)").params(j, a).update();
        }));
        assertInvariantsHold();
    }

    @Test
    void aBalanceCanNeverGoNegative() {
        Trader t = signup();
        long a = accounts.userAccount(t.id(), "INR", AccountKind.AVAILABLE);
        long r = accounts.userAccount(t.id(), "INR", AccountKind.RESERVED);
        assertThrows(DataIntegrityViolationException.class, () -> tx.executeWithoutResult(s -> ledger.post("overdraw:" + t.id(),
                Ledger.JournalType.RESERVE, null, "too much", Ledger.transfer(a, r, "INR", 100_000_000_01L))));
        assertInvariantsHold();
    }

    @Test
    void postingTheSameEventTwiceIsANoOp() {
        Trader t = signup();
        long a = accounts.userAccount(t.id(), "INR", AccountKind.AVAILABLE);
        long r = accounts.userAccount(t.id(), "INR", AccountKind.RESERVED);
        Boolean first = tx.execute(s -> ledger.post("once:" + t.id(), Ledger.JournalType.RESERVE, null, "x", Ledger.transfer(a, r, "INR", 10)));
        Boolean second = tx.execute(s -> ledger.post("once:" + t.id(), Ledger.JournalType.RESERVE, null, "x", Ledger.transfer(a, r, "INR", 10)));
        assertTrue(first);
        assertFalse(second);
        // Undo so the reservation invariant (reserved = open orders' holds) still holds for later tests.
        tx.executeWithoutResult(s -> ledger.post("undo:" + t.id(), Ledger.JournalType.RELEASE, null, "x", Ledger.transfer(r, a, "INR", 10)));
        assertInvariantsHold();
    }
}
