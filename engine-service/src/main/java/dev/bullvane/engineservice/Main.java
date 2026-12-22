package dev.bullvane.engineservice;

import com.sun.net.httpserver.HttpServer;
import dev.bullvane.protocol.Codec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code java -jar engine-service.jar}. Environment: {@code BULLVANE_KAFKA} (default localhost:19092),
 * {@code STATUS_PORT} (default 8082). {@code GET /status} returns every partition's state and every book's
 * sequence, depth and state hash.
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {
    }

    public static void main(String[] args) throws IOException {
        String bootstrap = System.getenv().getOrDefault("BULLVANE_KAFKA", "localhost:19092");
        int port = Integer.parseInt(System.getenv().getOrDefault("STATUS_PORT", "8082"));

        EngineService service = new EngineService(bootstrap).start();

        HttpServer http = HttpServer.create(new InetSocketAddress(port), 0);
        http.createContext("/status", ex -> {
            byte[] body = Codec.encode(service.status());
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        http.createContext("/metrics", ex -> {
            byte[] body = service.scrape().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        http.start();
        log.info("Engine service running against {}; status on http://localhost:{}/status, metrics on /metrics", bootstrap, port);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            http.stop(0);
            try {
                service.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }
}
