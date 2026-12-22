package dev.bullvane.marketdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.bullvane.engine.Side;
import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.EngineEvent;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Level;
import dev.bullvane.protocol.Topics;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.redpanda.RedpandaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The real service against Redpanda in Docker: it rebuilds from events already in the log at startup, then
 * streams new ones to a real WebSocket client.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MarketDataIntegrationTest {

    static final RedpandaContainer REDPANDA = new RedpandaContainer("redpandadata/redpanda:v26.3.2");
    static final JsonMapper JSON = JsonMapper.builder().build();

    static {
        REDPANDA.start();
        Topics.ensure(REDPANDA.getBootstrapServers());
        // Already in the log before the service starts: a resting bid and ask.
        send(new EventsMessage("XYZ", 1, List.of(new EngineEvent.Accepted(1)), List.of(new Level(Side.BUY, 20_000, 10))));
        send(new EventsMessage("XYZ", 2, List.of(new EngineEvent.Accepted(2)), List.of(new Level(Side.SELL, 20_010, 7))));
    }

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry r) {
        r.add("bullvane.md.kafka-bootstrap", REDPANDA::getBootstrapServers);
    }

    @LocalServerPort
    int port;

    @Test
    void rebuildsFromTheLogThenStreamsLiveUpdates() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        awaitHealthy(http);

        JsonNode book = JSON.readTree(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/md/book/XYZ")).build(),
                HttpResponse.BodyHandlers.ofString()).body());
        assertEquals("1000.00", book.at("/bids/0/0").asString(), "rebuilt from events that were in the log before start");
        assertEquals("1000.50", book.at("/asks/0/0").asString());

        LinkedBlockingQueue<JsonNode> inbox = new LinkedBlockingQueue<>();
        WebSocket ws = http.newWebSocketBuilder().buildAsync(URI.create("ws://localhost:" + port + "/ws"), new WebSocket.Listener() {
            final StringBuilder buf = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    inbox.add(JSON.readTree(buf.toString()));
                    buf.setLength(0);
                }
                w.request(1);
                return null;
            }
        }).get(10, TimeUnit.SECONDS);
        ws.sendText("{\"op\":\"subscribe\",\"channels\":[\"book.XYZ\",\"trades.XYZ\",\"tickers\"]}", true);

        JsonNode snapshot = next(inbox, "book.snapshot");
        assertEquals(1, snapshot.at("/bids").size());
        long seq = snapshot.get("seq").asLong();

        // A buyer takes 7 at the ask: the ask level disappears, a trade prints, the ticker updates.
        send(new EventsMessage("XYZ", 3, List.of(new EngineEvent.Accepted(3), new EngineEvent.Trade(1, 20_010, 7, 2, 9, 3, 8, Side.BUY)),
                List.of(new Level(Side.SELL, 20_010, 0))));

        JsonNode delta = next(inbox, "book.delta");
        assertEquals(seq + 1, delta.get("seq").asLong(), "contiguous sequence after the snapshot");
        assertEquals("[\"S\",\"1000.50\",0]", delta.at("/changes/0").toString());
        JsonNode trade = next(inbox, "trade");
        assertEquals("1000.50", trade.get("price").asString());
        assertEquals("BUY", trade.get("side").asString());
        assertEquals("1000.50", next(inbox, "ticker").get("last").asString());

        ws.sendText("{\"op\":\"ping\"}", true);
        assertTrue(next(inbox, "pong") != null);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS);
    }

    private void awaitHealthy(HttpClient http) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("market data never became healthy");
    }

    private static JsonNode next(LinkedBlockingQueue<JsonNode> inbox, String type) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode m = inbox.poll(500, TimeUnit.MILLISECONDS);
            if (m != null && m.get("type").asString().equals(type)) {
                return m;
            }
        }
        throw new AssertionError("no " + type + " message arrived");
    }

    private static void send(EventsMessage m) {
        try (KafkaProducer<String, byte[]> p = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, REDPANDA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName()))) {
            p.send(new ProducerRecord<>(Topics.EVENTS, 0, m.symbol(), Codec.encode(m))).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
