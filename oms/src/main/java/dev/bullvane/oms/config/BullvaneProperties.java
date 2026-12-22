package dev.bullvane.oms.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("bullvane")
public record BullvaneProperties(
        long startingCashPaise,
        Fees fees,
        Risk risk,
        Jwt jwt,
        Outbox outbox,
        EmbeddedPostgres embeddedPostgres,
        Exchange exchange,
        Bots bots,
        Breaker breaker,
        boolean seedDemo) {

    /**
     * Circuit breaker. {@code bandBps} and {@code windowMillis} configure the engines when they run inside
     * this process (the engine service has its own settings). {@code haltSeconds}: how long a price-band
     * halt lasts before this service sends RESUME.
     */
    public record Breaker(int bandBps, long windowMillis, int haltSeconds) {
    }

    /** Trading-bot accounts to create on start (empty: none). Their password is shared with the bots service. */
    public record Bots(java.util.List<String> accounts, String password, long extraCashPaise, long sharesPerSymbol) {
        public Bots {
            accounts = accounts == null ? java.util.List.of() : accounts;
        }
    }

    /**
     * {@code embedded}: engines run inside this process, fed straight from the outbox (no Kafka needed).
     * {@code kafka}: commands go to Kafka and the separate engine service matches them.
     */
    public record Exchange(String mode, String kafkaBootstrap, String engineStatusUrl) {
        public boolean kafka() {
            return "kafka".equals(mode);
        }
    }

    public record Fees(int takerBps, int makerBps) {
    }

    public record Risk(int priceBandBps, int marketProtectionBps, long maxOrderValuePaise) {
    }

    public record Jwt(String issuer, int accessTokenMinutes, int refreshTokenDays, String privateKey, String publicKey) {
    }

    public record Outbox(long pollIntervalMs) {
    }

    public record EmbeddedPostgres(boolean enabled, int port, String dataDir) {
    }
}
