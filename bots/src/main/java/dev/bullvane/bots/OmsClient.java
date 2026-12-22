package dev.bullvane.bots;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A bot's connection to the order service: the same public API and rules as a person. Logs in with its own
 * account, re-logs in when the access token expires, and retries a timed-out order with the <b>same</b>
 * {@code Idempotency-Key}, so a lost response can never turn into a second order.
 */
public final class OmsClient implements Exchange {

    private static final int ATTEMPTS = 3;

    private final HttpClient http;
    private final String base;
    private final String email;
    private final String password;
    private final JsonMapper json;
    private final Duration timeout;
    private volatile String token;

    public OmsClient(HttpClient http, String base, String email, String password, JsonMapper json, Duration timeout) {
        this.http = http;
        this.base = base;
        this.email = email;
        this.password = password;
        this.json = json;
        this.timeout = timeout;
    }

    public void login() {
        Map<String, String> body = Map.of("email", email, "password", password);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(base + "/v1/auth/login"))
                .timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build());
        if (r.statusCode() != 200) {
            throw new IllegalStateException("login failed for " + email + ": HTTP " + r.statusCode() + " " + r.body());
        }
        token = json.readTree(r.body()).get("accessToken").asString();
    }

    @Override
    public Placed place(Order o) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", o.symbol());
        body.put("side", o.side());
        body.put("type", o.type());
        body.put("tif", o.tif());
        if (!"MARKET".equals(o.type())) {
            body.put("price", BigDecimal.valueOf(o.priceTicks() * 5, 2));
        }
        body.put("qty", o.qty());
        String payload = json.writeValueAsString(body);
        String key = UUID.randomUUID().toString();               // one key per order, reused by every retry
        IOException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                HttpResponse<String> r = authed(() -> HttpRequest.newBuilder(URI.create(base + "/v1/orders"))
                        .timeout(timeout).header("Content-Type", "application/json").header("Idempotency-Key", key)
                        .POST(HttpRequest.BodyPublishers.ofString(payload)));
                JsonNode n = json.readTree(r.body());
                if (r.statusCode() == 201) {
                    return new Placed(n.get("id").asLong(), null);
                }
                if (r.statusCode() >= 500) {
                    last = new IOException("HTTP " + r.statusCode());
                    continue;
                }
                return new Placed(0, n.at("/error/code").asString("HTTP_" + r.statusCode()));
            } catch (IOException e) {
                last = e;                                        // timeout or connection reset: safe to retry, same key
            }
        }
        return new Placed(0, "UNREACHABLE" + (last == null ? "" : ": " + last.getMessage()));
    }

    @Override
    public void cancel(long orderId) {
        try {
            authed(() -> HttpRequest.newBuilder(URI.create(base + "/v1/orders/" + orderId)).timeout(timeout).DELETE());
        } catch (IOException e) {
            // best effort: the next requote lists open orders again
        }
    }

    @Override
    public List<OpenOrder> openOrders(String symbol) {
        try {
            HttpResponse<String> r = authed(() -> HttpRequest.newBuilder(
                    URI.create(base + "/v1/orders?open=true&limit=200&symbol=" + symbol)).timeout(timeout).GET());
            List<OpenOrder> out = new ArrayList<>();
            if (r.statusCode() == 200) {
                for (JsonNode o : json.readTree(r.body())) {
                    if (o.get("price").isNull()) {
                        continue;
                    }
                    out.add(new OpenOrder(o.get("id").asLong(), o.get("symbol").asString(), o.get("side").asString(),
                            ticks(o.get("price").asString()), o.get("qty").asLong() - o.get("filledQty").asLong()));
                }
            }
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public Map<String, Holding> balances() {
        try {
            HttpResponse<String> r = authed(() -> HttpRequest.newBuilder(URI.create(base + "/v1/balances")).timeout(timeout).GET());
            Map<String, Holding> out = new HashMap<>();
            if (r.statusCode() == 200) {
                for (JsonNode b : json.readTree(r.body())) {
                    String asset = b.get("asset").asString();
                    boolean cash = "INR".equals(asset);
                    out.put(asset, new Holding(amount(b.get("available").asString(), cash), amount(b.get("reserved").asString(), cash)));
                }
            }
            return out;
        } catch (IOException e) {
            return Map.of();
        }
    }

    private interface RequestFactory {
        HttpRequest.Builder build();
    }

    /** Sends with the current token; on 401 logs in again once and retries. */
    private HttpResponse<String> authed(RequestFactory f) throws IOException {
        if (token == null) {
            login();
        }
        HttpResponse<String> r = sendChecked(f.build().header("Authorization", "Bearer " + token).build());
        if (r.statusCode() == 401) {
            login();
            r = sendChecked(f.build().header("Authorization", "Bearer " + token).build());
        }
        return r;
    }

    private HttpResponse<String> send(HttpRequest req) {
        try {
            return sendChecked(req);
        } catch (IOException e) {
            throw new IllegalStateException("order service unreachable at " + base, e);
        }
    }

    private HttpResponse<String> sendChecked(HttpRequest req) throws IOException {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    static long ticks(String rupees) {
        return new BigDecimal(rupees).movePointRight(2).longValueExact() / 5;
    }

    private static long amount(String s, boolean cash) {
        return cash ? new BigDecimal(s).movePointRight(2).longValueExact() : Long.parseLong(s);
    }
}
