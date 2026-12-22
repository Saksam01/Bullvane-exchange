package dev.bullvane.marketdata;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("bullvane.md")
public record MdProperties(String kafkaBootstrap, int maxBacklog, long stuckTimeoutMs) {
}
