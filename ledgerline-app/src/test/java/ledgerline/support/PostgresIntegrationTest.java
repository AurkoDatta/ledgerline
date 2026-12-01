package ledgerline.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Starts the api role against the shared container. Flyway runs as the owner role and the
 * application connects as the app role, the same split as in compose.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("api")
// Several cached test contexts share one container (max_connections 100), so each keeps a smaller pool.
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=16")
public abstract class PostgresIntegrationTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", LedgerlinePostgres::jdbcUrl);
        registry.add("spring.datasource.password", () -> LedgerlinePostgres.password("ledgerline_app"));
        registry.add("spring.flyway.password", () -> LedgerlinePostgres.password("ledgerline_owner"));
        registry.add("ledgerline.api-key", () -> LedgerlinePostgres.API_KEY);
    }
}
