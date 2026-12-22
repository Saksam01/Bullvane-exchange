package dev.bullvane.marketdata;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration(proxyBeanMethods = false)
@EnableWebSocket
class WebConfig implements WebSocketConfigurer {

    private final MdWebSocketHandler handler;

    WebConfig(MdWebSocketHandler handler) {
        this.handler = handler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws").setAllowedOriginPatterns("*");   // public market data
    }

    /** Not ready to serve until the books are rebuilt from the log. */
    @Bean
    HealthIndicator marketData(MarketDataHub hub) {
        return () -> hub.caughtUp() ? Health.up().build() : Health.outOfService().withDetail("state", "replaying log").build();
    }
}
