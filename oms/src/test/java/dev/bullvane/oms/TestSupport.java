package dev.bullvane.oms;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.bullvane.oms.auth.UserService;
import dev.bullvane.oms.exchange.Invariants;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Helpers shared by the integration tests: a real PostgreSQL (embedded, no Docker), signing up traders,
 * placing orders over HTTP, and waiting for settlement. Subclasses choose the Spring context.
 */
public abstract class TestSupport {

    static final EmbeddedPostgres PG;
    private static final AtomicInteger USERS = new AtomicInteger();

    static {
        try {
            PG = EmbeddedPostgres.builder().start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Points the context at its own database in the shared server, created on first use. */
    protected static void useDatabase(DynamicPropertyRegistry r, String name) {
        if (!"postgres".equals(name)) {
            try (var c = PG.getPostgresDatabase().getConnection(); var st = c.createStatement()) {
                var rs = st.executeQuery("SELECT 1 FROM pg_database WHERE datname = '" + name + "'");
                if (!rs.next()) {
                    st.execute("CREATE DATABASE " + name);
                }
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        }
        r.add("spring.datasource.url", () -> PG.getJdbcUrl("postgres", name));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "");
    }

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected JsonMapper json;
    @Autowired
    protected JdbcClient db;
    @Autowired
    protected UserService users;
    @Autowired
    protected Invariants invariants;

    /** A signed-up user and their access token. */
    protected record Trader(long id, String token) {
    }

    protected Trader signup() {
        String email = "trader" + USERS.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.dev";
        JsonNode body = call(post("/v1/auth/signup").contentType(MediaType.APPLICATION_JSON).content(
                "{\"email\":\"" + email + "\",\"password\":\"correct-horse-battery\",\"displayName\":\"Test\"}"), 201);
        return new Trader(body.at("/user/id").asLong(), body.get("accessToken").asString());
    }

    protected Trader signupWithShares(String symbol, long qty) {
        Trader t = signup();
        users.issueShares(t.id(), symbol, qty, "test:" + t.id() + ":" + symbol);
        return t;
    }

    protected MvcResult placeRaw(Trader t, String key, String body) {
        try {
            var req = post("/v1/orders").header("Authorization", "Bearer " + t.token())
                    .contentType(MediaType.APPLICATION_JSON).content(body);
            if (key != null) {
                req.header("Idempotency-Key", key);
            }
            return mvc.perform(req).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected JsonNode limit(Trader t, String symbol, String side, String price, long qty) {
        return order(t, "{\"symbol\":\"" + symbol + "\",\"side\":\"" + side + "\",\"type\":\"LIMIT\",\"price\":" + price + ",\"qty\":" + qty + "}");
    }

    protected JsonNode order(Trader t, String body) {
        MvcResult r = placeRaw(t, UUID.randomUUID().toString(), body);
        assertStatus(r, 201);
        return parse(r);
    }

    protected JsonNode cancel(Trader t, long orderId) {
        return call(delete("/v1/orders/" + orderId).header("Authorization", "Bearer " + t.token()), 202);
    }

    protected JsonNode getAs(Trader t, String path) {
        return call(get(path).header("Authorization", "Bearer " + t.token()), 200);
    }

    /** Balance of one asset as {available, reserved} strings. */
    protected String[] balance(Trader t, String asset) {
        for (JsonNode b : getAs(t, "/v1/balances")) {
            if (b.get("asset").asString().equals(asset)) {
                return new String[]{b.get("available").asString(), b.get("reserved").asString()};
            }
        }
        return new String[]{"0", "0"};
    }

    protected JsonNode call(org.springframework.test.web.servlet.RequestBuilder req, int expected) {
        try {
            MvcResult r = mvc.perform(req).andReturn();
            assertStatus(r, expected);
            return parse(r);
        } catch (Exception e) {
            throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
        }
    }

    protected JsonNode parse(MvcResult r) {
        try {
            String s = r.getResponse().getContentAsString();
            return s.isEmpty() ? null : json.readTree(s);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    protected static void assertStatus(MvcResult r, int expected) {
        try {
            if (r.getResponse().getStatus() != expected) {
                throw new AssertionError("expected HTTP " + expected + " but got " + r.getResponse().getStatus()
                        + ": " + r.getResponse().getContentAsString());
            }
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits until every committed command has been matched and settled. */
    /**
     * The state hash of the symbol's book rebuilt from scratch: every command in the outbox (the source of the
     * whole log), with its recorded time, through a fresh engine with these circuit breaker settings.
     */
    protected String replayHash(String symbol, int bandBps, long windowMillis) {
        dev.bullvane.engine.MatchingEngine fresh = new dev.bullvane.engine.MatchingEngine(symbol,
                dev.bullvane.engine.EventSink.NOOP, bandBps, windowMillis);
        db.sql("""
                        SELECT seq, command, order_id, user_id, side, tif, price_ticks, qty, (EXTRACT(EPOCH FROM created_at) * 1000)::bigint
                        FROM outbox WHERE symbol = ? ORDER BY seq""")
                .param(symbol)
                .query(rs -> {
                    String side = rs.getString(5);
                    String tif = rs.getString(6);
                    fresh.process(rs.getLong(1), rs.getLong(9), new dev.bullvane.protocol.CommandMessage(symbol, rs.getLong(1),
                            rs.getString(2), rs.getLong(3), rs.getLong(4), side == null ? null : dev.bullvane.engine.Side.valueOf(side),
                            tif == null ? null : dev.bullvane.engine.TimeInForce.valueOf(tif), rs.getLong(7), rs.getLong(8)).toCommand());
                });
        return Long.toHexString(fresh.stateHash());
    }

    protected void awaitSettled() {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            Boolean done = db.sql("""
                            SELECT bool_and(p.applied_seq = s.next_seq - 1)
                            FROM settlement_progress p JOIN symbol_sequences s USING (symbol)""")
                    .query(Boolean.class).single();
            if (Boolean.TRUE.equals(done)) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        String state = db.sql("""
                        SELECT string_agg(p.symbol || ' applied=' || p.applied_seq || ' next=' || s.next_seq
                               || ' outbox=' || (SELECT COUNT(*) FROM outbox o WHERE o.symbol = p.symbol)
                               || ' maxOutbox=' || (SELECT COALESCE(MAX(seq), 0) FROM outbox o WHERE o.symbol = p.symbol), '; ')
                        FROM settlement_progress p JOIN symbol_sequences s USING (symbol)
                        WHERE p.applied_seq <> s.next_seq - 1""").query(String.class).single();
        throw new AssertionError("settlement did not catch up within 60 s: " + state);
    }

    protected void assertInvariantsHold() {
        awaitSettled();
        Invariants.Report report = invariants.check();
        assertTrue(report.ok(), () -> "invariants broken: " + report.checks());
    }
}
