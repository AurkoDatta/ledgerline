package ledgerline.consumer;

import io.micrometer.core.instrument.MeterRegistry;
import ledgerline.support.LedgerlineKafka;
import ledgerline.support.LedgerlinePostgres;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The consumer role against a real Postgres and Kafka. The context closes after each class, so only
 * one consumer is in the group at a time and none keeps running into later test classes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("consumer")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class ConsumerIntegrationTest {

    @Autowired
    MeterRegistry meters;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        LedgerlinePostgres.migrate();
        ConsumerTestSupport.ensureTopic();
        registry.add("spring.datasource.url", LedgerlinePostgres::jdbcUrl);
        registry.add("spring.datasource.password", () -> LedgerlinePostgres.password("ledgerline_consumer"));
        registry.add("ledgerline.kafka.bootstrap", LedgerlineKafka::bootstrapServers);
    }

    double duplicatesSkipped() {
        return meters.get("ledgerline.consumer.duplicates.skipped").counter().count();
    }
}
