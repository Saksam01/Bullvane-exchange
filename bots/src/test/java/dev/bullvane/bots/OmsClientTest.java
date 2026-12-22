package dev.bullvane.bots;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The client against a stub order service that can be slow or reject tokens. */
class OmsClientTest {

    private HttpServer server;
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final AtomicInteger logins = new AtomicInteger();
    private final AtomicInteger orderCalls = new AtomicInteger();
    private volatile int slowCalls;
    private volatile boolean expireFirstToken;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/auth/login", ex -> reply(ex, 200, "{\"accessToken\":\"t" + logins.incrementAndGet() + "\"}"));
        server.createContext("/v1/orders", ex -> {
            if (expireFirstToken && "Bearer t1".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{\"error\":{\"code\":\"UNAUTHORIZED\"}}");
                return;
            }
            int n = orderCalls.incrementAndGet();
            keys.add(ex.getRequestHeaders().getFirst("Idempotency-Key"));
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (n <= slowCalls) {
                sleep(1_500);                                     // longer than the client's timeout: response lost
            }
            reply(ex, 201, "{\"id\":42,\"status\":\"PENDING_NEW\"}");
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private OmsClient client() {
        return new OmsClient(HttpClient.newHttpClient(), "http://127.0.0.1:" + server.getAddress().getPort(),
                "mm-01@bots.bullvane.dev", "test-password-123", JsonMapper.builder().build(), Duration.ofMillis(500));
    }

    @Test
    void aTimedOutOrderIsRetriedWithTheSameIdempotencyKey() {
        slowCalls = 2;
        Exchange.Placed p = client().place(new Exchange.Order("INFY", "BUY", "LIMIT", "GTC", 31_226, 10));
        assertEquals(42, p.orderId());
        assertEquals(3, keys.size(), "two lost responses, then success");
        assertEquals(1, keys.stream().distinct().count(), "every attempt carried the same key, so the server places it once");
        assertTrue(bodies.getFirst().contains("\"price\":1561.30"), bodies.getFirst());
    }

    @Test
    void eachNewOrderGetsItsOwnKey() {
        OmsClient c = client();
        c.place(new Exchange.Order("INFY", "BUY", "MARKET", "IOC", 0, 1));
        c.place(new Exchange.Order("INFY", "BUY", "MARKET", "IOC", 0, 1));
        assertEquals(2, keys.stream().distinct().count());
        assertTrue(!bodies.getFirst().contains("price"), "no price on a market order");
    }

    @Test
    void anExpiredTokenTriggersOneFreshLogin() {
        expireFirstToken = true;
        OmsClient c = client();
        c.login();
        assertEquals(42, c.place(new Exchange.Order("TCS", "SELL", "LIMIT", "GTC", 70_000, 5)).orderId());
        assertEquals(2, logins.get());
    }

    @Test
    void pricesConvertBetweenRupeesAndTicks() {
        assertEquals(31_226, OmsClient.ticks("1561.30"));
        assertEquals(1, OmsClient.ticks("0.05"));
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(b);
            }
        } catch (IOException e) {
            // the client gave up already
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
