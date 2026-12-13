package ledgerline.consumer;

import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import ledgerline.mutation.MutationSwitches;
import ledgerline.relay.TransferPostedTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@Profile("consumer")
class ConsumerConfiguration {

    @Bean
    InboxConsumer inboxConsumer(DownstreamRepository downstream, JsonMapper json, MutationSwitches mutations,
                                PlatformTransactionManager transactionManager, MeterRegistry meters,
                                @Value("${ledgerline.kafka.bootstrap}") String bootstrap,
                                // Only tests lower this, to force a rebalance without waiting a minute.
                                @Value("${ledgerline.consumer.max-poll-interval-ms:60000}") int maxPollIntervalMs) {
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Map<String, Object> config = Map.ofEntries(
                Map.entry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap),
                Map.entry(ConsumerConfig.GROUP_ID_CONFIG, BatchApplier.GROUP_ID),
                Map.entry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false),
                Map.entry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"),
                Map.entry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 200),
                Map.entry(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, maxPollIntervalMs),
                Map.entry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 15000),
                Map.entry(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 3000),
                Map.entry(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15000),
                Map.entry(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class),
                Map.entry(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class));
        return new InboxConsumer(() -> new KafkaConsumer<>(config),
                () -> TransferPostedTopic.ensureExists(bootstrap),
                transactions,
                new BatchApplier(downstream, json, mutations.skipInbox()),
                meters,
                mutations.commitOffsetFirst());
    }
}
