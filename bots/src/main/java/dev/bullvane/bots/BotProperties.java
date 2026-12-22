package dev.bullvane.bots;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("bullvane.bots")
public record BotProperties(String omsUrl, String mdUrl, String password, Level level,
                            List<String> marketMakers, List<String> noise, List<String> momentum) {

    public BotProperties {
        marketMakers = marketMakers == null ? List.of() : marketMakers;
        noise = noise == null ? List.of() : noise;
        momentum = momentum == null ? List.of() : momentum;
    }
}
