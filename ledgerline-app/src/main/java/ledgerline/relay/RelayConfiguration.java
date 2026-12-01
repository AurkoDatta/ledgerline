package ledgerline.relay;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import ledgerline.outbox.OutboxRepository;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@Profile("relay")
class RelayConfiguration {

    @Bean
    OutboxRelay outboxRelay(OutboxRepository outbox, PlatformTransactionManager transactionManager,
                            @Value("${ledgerline.kafka.bootstrap}") String bootstrap) {
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return new OutboxRelay(outbox, transactions,
                () -> new KafkaProducer<>(RelaySettings.producer(bootstrap)),
                () -> TransferPostedTopic.ensureExists(bootstrap));
    }

    /** Rows not yet published, read from the database at scrape time; NaN while it cannot be read. */
    @Bean
    Gauge outboxUnpublishedGauge(OutboxRepository outbox, MeterRegistry meters) {
        return Gauge.builder("ledgerline.outbox.unpublished", outbox, OutboxRelayGauge::read)
                .description("Outbox rows not yet published to Kafka")
                .register(meters);
    }

    private static final class OutboxRelayGauge {
        static double read(OutboxRepository outbox) {
            try {
                return outbox.unpublishedCount();
            } catch (RuntimeException e) {
                return Double.NaN;
            }
        }
    }
}
