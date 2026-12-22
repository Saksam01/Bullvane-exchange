package dev.bullvane.oms;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole order service in embedded-exchange mode (engines in-process, no Kafka), against a real
 * PostgreSQL. Requests go through the real HTTP layer, security filters and JWTs.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class IntegrationTest extends TestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        useDatabase(r, "postgres");
    }
}
