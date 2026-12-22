package dev.bullvane.oms.config;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs a real PostgreSQL server inside the JVM process, for development without Docker.
 * Enabled with {@code bullvane.embedded-postgres.enabled=true} (the {@code dev} profile).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "bullvane.embedded-postgres.enabled", havingValue = "true")
class EmbeddedPostgresConfig {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedPostgresConfig.class);

    @Bean(destroyMethod = "close")
    EmbeddedPostgres embeddedPostgres(BullvaneProperties props) throws IOException {
        BullvaneProperties.EmbeddedPostgres cfg = props.embeddedPostgres();
        EmbeddedPostgres pg = EmbeddedPostgres.builder()
                .setPort(cfg.port())
                .setDataDirectory(Path.of(cfg.dataDir()).toAbsolutePath())
                .setCleanDataDirectory(false)
                .start();
        log.info("Embedded PostgreSQL running on port {} with data in {}", cfg.port(), cfg.dataDir());
        return pg;
    }

    @Bean
    DataSource dataSource(EmbeddedPostgres pg) {
        return DataSourceBuilder.create()
                .url(pg.getJdbcUrl("postgres", "postgres"))
                .username("postgres")
                .build();
    }
}
