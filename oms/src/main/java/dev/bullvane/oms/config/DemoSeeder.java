package dev.bullvane.oms.config;

import dev.bullvane.oms.auth.UserService;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Development only ({@code bullvane.seed-demo=true}): a demo trader with a few holdings, so the
 * "Use the demo account" button on the sign-in page has something to show.
 */
@Component
@ConditionalOnProperty(name = "bullvane.seed-demo", havingValue = "true")
class DemoSeeder implements ApplicationRunner {

    static final String DEMO_EMAIL = "demo@bullvane.dev";
    static final String DEMO_PASSWORD = "demo-trader-2026";   // local development value only

    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);

    private final UserService users;
    private final JdbcClient db;

    DemoSeeder(UserService users, JdbcClient db) {
        this.users = users;
        this.db = db;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (db.sql("SELECT COUNT(*) FROM users WHERE email = ?").param(DEMO_EMAIL).query(Long.class).single() > 0) {
            return;
        }
        UserService.User demo = users.signup(DEMO_EMAIL, DEMO_PASSWORD, "Demo Trader", "TRADER");
        Map.of("INFY", 120L, "TCS", 15L, "RELIANCE", 10L, "HDFCBANK", 20L, "ITC", 100L, "SBIN", 25L)
                .forEach((symbol, qty) -> users.issueShares(demo.id(), symbol, qty, "demo:" + symbol));
        log.info("Seeded demo account {}", DEMO_EMAIL);
    }
}
