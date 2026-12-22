package dev.bullvane.oms.auth;

import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.common.Money;
import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.oms.ledger.AccountKind;
import dev.bullvane.oms.ledger.Accounts;
import dev.bullvane.oms.ledger.Ledger;
import java.util.Locale;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    public record User(long id, String email, String displayName, String role) {
    }

    private final JdbcClient db;
    private final PasswordEncoder passwords;
    private final Accounts accounts;
    private final Ledger ledger;
    private final long startingCash;

    public UserService(JdbcClient db, PasswordEncoder passwords, Accounts accounts, Ledger ledger, BullvaneProperties props) {
        this.db = db;
        this.passwords = passwords;
        this.accounts = accounts;
        this.ledger = ledger;
        this.startingCash = props.startingCashPaise();
    }

    /**
     * Creates the user and credits the starting virtual cash. The cash comes from the platform's
     * issuance account through a normal journal entry, so the total money supply stays exact.
     */
    @Transactional
    public User signup(String email, String password, String displayName, String role) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        long id;
        try {
            id = db.sql("INSERT INTO users (email, password_hash, display_name, role) VALUES (?, ?, ?, ?) RETURNING id")
                    .params(normalized, passwords.encode(password), displayName.trim(), role)
                    .query(Long.class)
                    .single();
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "An account with this email already exists");
        }
        long available = accounts.userAccount(id, Money.INR, AccountKind.AVAILABLE);
        accounts.userAccount(id, Money.INR, AccountKind.RESERVED);
        long issuance = accounts.platformAccount(Money.INR, AccountKind.ISSUANCE);
        ledger.post("mint:" + id, Ledger.JournalType.MINT, null,
                "Opening balance (virtual money) for user " + id,
                Ledger.transfer(issuance, available, Money.INR, startingCash));
        return new User(id, normalized, displayName.trim(), role);
    }

    public User login(String email, String password) {
        record Row(User user, String hash) {
        }
        Optional<Row> row = db.sql("SELECT id, email, display_name, role, password_hash FROM users WHERE email = ?")
                .param(email.trim().toLowerCase(Locale.ROOT))
                .query((rs, n) -> new Row(new User(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), rs.getString(5)))
                .optional();
        // Same error for unknown email and wrong password, so the API doesn't reveal which emails exist.
        if (row.isEmpty() || !passwords.matches(password, row.get().hash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email or password is incorrect");
        }
        return row.get().user();
    }

    public User get(long id) {
        return db.sql("SELECT id, email, display_name, role FROM users WHERE id = ?")
                .param(id)
                .query((rs, n) -> new User(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                .optional()
                .orElseThrow(() -> ApiException.notFound("User not found"));
    }

    /** Extra virtual cash from the issuance account (bots get a bigger float than people). Idempotent per {@code ref}. */
    @Transactional
    public void mint(long userId, long paise, String ref) {
        long issuance = accounts.platformAccount(Money.INR, AccountKind.ISSUANCE);
        long available = accounts.userAccount(userId, Money.INR, AccountKind.AVAILABLE);
        ledger.post("mint:" + ref, Ledger.JournalType.MINT, null, "Extra virtual cash for user " + userId,
                Ledger.transfer(issuance, available, Money.INR, paise));
    }

    /**
     * Gives a user shares from the platform's issuance account. Used to seed market-making bots
     * and the demo account; there is no public endpoint for it.
     */
    @Transactional
    public void issueShares(long userId, String symbol, long qty, String ref) {
        long issuance = accounts.platformAccount(symbol, AccountKind.ISSUANCE);
        long available = accounts.userAccount(userId, symbol, AccountKind.AVAILABLE);
        accounts.userAccount(userId, symbol, AccountKind.RESERVED);
        ledger.post("issue:" + ref, Ledger.JournalType.ISSUE, null,
                "Issued " + qty + " " + symbol + " to user " + userId,
                Ledger.transfer(issuance, available, symbol, qty));
    }
}
