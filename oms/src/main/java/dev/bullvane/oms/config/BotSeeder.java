package dev.bullvane.oms.config;

import dev.bullvane.oms.auth.UserService;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Creates the trading-bot accounts listed in {@code bullvane.bots.accounts}, each with extra virtual cash and
 * a stock of every symbol. Bots then trade through the public API like anyone else. Idempotent.
 */
@Component
@Order(10)
class BotSeeder implements ApplicationRunner {

    static final String DOMAIN = "@bots.bullvane.dev";
    private static final Logger log = LoggerFactory.getLogger(BotSeeder.class);

    private final UserService users;
    private final JdbcClient db;
    private final BullvaneProperties.Bots cfg;

    BotSeeder(UserService users, JdbcClient db, BullvaneProperties props) {
        this.users = users;
        this.db = db;
        this.cfg = props.bots();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (cfg == null || cfg.accounts().isEmpty()) {
            return;
        }
        if (cfg.password() == null || cfg.password().length() < 12) {
            throw new IllegalStateException("bullvane.bots.password must be set (12+ characters) when bot accounts are configured");
        }
        List<String> symbols = db.sql("SELECT symbol FROM symbols ORDER BY symbol").query(String.class).list();
        int created = 0;
        for (String name : cfg.accounts()) {
            String email = name + DOMAIN;
            if (db.sql("SELECT COUNT(*) FROM users WHERE email = ?").param(email).query(Long.class).single() > 0) {
                continue;
            }
            UserService.User bot = users.signup(email, cfg.password(), name, "BOT");
            users.mint(bot.id(), cfg.extraCashPaise(), "bot:" + name);
            for (String s : symbols) {
                users.issueShares(bot.id(), s, cfg.sharesPerSymbol(), "bot:" + name + ":" + s);
            }
            created++;
        }
        if (created > 0) {
            log.info("Created {} bot accounts", created);
        }
    }
}
