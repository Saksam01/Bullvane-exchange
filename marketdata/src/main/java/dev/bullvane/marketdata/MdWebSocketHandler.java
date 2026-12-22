package dev.bullvane.marketdata;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code ws://host:8083/ws}. Client messages:
 * <pre>
 * {"op":"subscribe","channels":["book.INFY","trades.INFY","candles.INFY.1m","tickers"]}
 * {"op":"unsubscribe","channels":[...]}
 * {"op":"resync","channel":"book.INFY"}        after noticing a sequence gap
 * {"op":"ping"}                                 answered with {"type":"pong"}
 * </pre>
 */
@Component
class MdWebSocketHandler extends TextWebSocketHandler {

    private final MarketDataHub hub;
    private final JsonMapper json;
    private final Map<String, ClientSession> sessions = new ConcurrentHashMap<>();

    MdWebSocketHandler(MarketDataHub hub, JsonMapper json) {
        this.hub = hub;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) {
        ClientSession s = new ClientSession(new SocketOutbound(ws));
        sessions.put(ws.getId(), s);
        hub.connect(s);
        s.start();
    }

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
        ClientSession s = sessions.get(ws.getId());
        if (s == null) {
            return;
        }
        JsonNode m;
        try {
            m = json.readTree(message.getPayload());
        } catch (RuntimeException e) {
            s.offer("{\"type\":\"error\",\"message\":\"Malformed JSON\"}");
            return;
        }
        String op = m.path("op").asString("");
        List<String> channels = channels(m);
        switch (op) {
            case "subscribe" -> channels.forEach(c -> hub.subscribe(s, c));
            case "unsubscribe" -> channels.forEach(c -> hub.unsubscribe(s, c));
            case "resync" -> channels.forEach(c -> hub.resync(s, c));
            case "ping" -> s.offer("{\"type\":\"pong\"}");
            default -> s.offer("{\"type\":\"error\",\"message\":\"Unknown op\"}");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        ClientSession s = sessions.remove(ws.getId());
        if (s != null) {
            s.stop();
            hub.disconnect(s);
        }
    }

    private static List<String> channels(JsonNode m) {
        if (m.has("channel")) {
            return List.of(m.get("channel").asString());
        }
        if (m.path("channels").isArray()) {
            return m.get("channels").valueStream().map(JsonNode::asString).limit(MarketDataHub.MAX_CHANNELS).toList();
        }
        return List.of();
    }

    private record SocketOutbound(WebSocketSession ws) implements ClientSession.Outbound {
        @Override
        public String id() {
            return ws.getId();
        }

        @Override
        public void send(String text) throws IOException {
            ws.sendMessage(new TextMessage(text));
        }

        @Override
        public void close(int code, String reason) {
            try {
                ws.close(new CloseStatus(code, reason));
            } catch (IOException ignored) {
                // already gone
            }
        }

        @Override
        public boolean isOpen() {
            return ws.isOpen();
        }
    }
}
