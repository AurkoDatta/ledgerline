package ledgerline.relay;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import ledgerline.schema.LedgerFixture;
import ledgerline.support.ApiClient;
import ledgerline.support.LedgerlineKafka;
import ledgerline.support.LedgerlinePostgres;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The relay role against a real Postgres and Kafka. Outbox rows are written with plain SQL as the
 * app role, in the same shape posting writes, so a consumer reading the shared topic later can
 * apply them. The context is closed after this class, so the relay never publishes rows that later
 * test classes expect to find unpublished.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("relay")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxRelayIT {

    private static final Duration PUBLISH_WAIT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        LedgerlinePostgres.migrate();
        registry.add("spring.datasource.url", LedgerlinePostgres::jdbcUrl);
        registry.add("spring.datasource.password", () -> LedgerlinePostgres.password("ledgerline_relay"));
        registry.add("ledgerline.kafka.bootstrap", LedgerlineKafka::bootstrapServers);
    }

    @Test
    void createsTheTopicWithThreePartitions() throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                LedgerlineKafka.bootstrapServers()))) {
            awaitTrue("topic exists", () -> topicNames(admin).contains(TransferPostedTopic.NAME));
            TopicDescription topic = admin.describeTopics(List.of(TransferPostedTopic.NAME))
                    .allTopicNames().get().get(TransferPostedTopic.NAME);
            assertThat(topic.partitions()).hasSize(3);
            assertThat(topic.partitions()).allSatisfy(p -> assertThat(p.replicas()).hasSize(1));
        }
    }

    @Test
    void publishesEveryRowOnceWithKeyHeadersAndPayload() throws Exception {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            rows.add(commitOutboxRow());
        }

        awaitPublished(rows);

        Map<UUID, List<ConsumerRecord<String, String>>> records = recordsFor(rows);
        for (Row row : rows) {
            assertThat(records.get(row.eventId)).as("records for %s", row.eventId).hasSize(1);
            ConsumerRecord<String, String> record = records.get(row.eventId).getFirst();
            assertThat(record.key()).isEqualTo(row.transferId.toString());
            assertThat(header(record, "event-type")).isEqualTo("TransferPosted");
            assertThat(record.value()).isEqualTo(storedPayload(row.id));
        }
    }

    @Test
    void publishesARowWhoseTransactionCommitsAfterAHigherId() throws Exception {
        try (Connection slow = LedgerlinePostgres.connect("ledgerline_app")) {
            slow.setAutoCommit(false);
            UUID slowTransfer = LedgerFixture.insertBalancedTransfer(slow, 10);
            Row early = insertOutboxRow(slow, slowTransfer);

            Row late = commitOutboxRow();
            assertThat(late.id).isGreaterThan(early.id);
            awaitPublished(List.of(late));

            slow.commit();
            awaitPublished(List.of(early));
            assertThat(recordsFor(List.of(early)).get(early.eventId)).hasSize(1);
        }
    }

    @Test
    void aFailedSendRollsBackAndTheRowsGoOutOnceTheBrokerReturns() throws Exception {
        awaitTrue("relay idle", () -> unpublished() == 0);
        List<Row> rows = new ArrayList<>();
        LedgerlineKafka.pause();
        try {
            for (int i = 0; i < 5; i++) {
                rows.add(commitOutboxRow());
            }
            // Past delivery.timeout.ms plus the ack wait, so at least one send has failed by now.
            Thread.sleep(OutboxRelay.ACK_WAIT.plusSeconds(3));

            assertThat(publishedCount(rows)).isZero();
            assertThat(gauge()).isGreaterThanOrEqualTo(rows.size());
        } finally {
            LedgerlineKafka.unpause();
        }

        awaitPublished(rows);
        Map<UUID, List<ConsumerRecord<String, String>>> records = recordsFor(rows);
        assertThat(rows).allSatisfy(row -> assertThat(records.get(row.eventId)).isNotEmpty());
    }

    @Test
    void recreatesTheTopicIfItDisappearsWhileRunning() throws Exception {
        awaitTrue("relay idle", () -> unpublished() == 0);
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                LedgerlineKafka.bootstrapServers()))) {
            admin.deleteTopics(List.of(TransferPostedTopic.NAME)).all().get();
            awaitTrue("topic deleted", () -> !topicNames(admin).contains(TransferPostedTopic.NAME));

            List<Row> rows = List.of(commitOutboxRow(), commitOutboxRow());

            awaitPublished(rows);
            assertThat(topicNames(admin)).contains(TransferPostedTopic.NAME);
            assertThat(recordsFor(rows)).hasSize(2);
        }
    }

    @Test
    void exportsTheUnpublishedGauge() {
        awaitTrue("relay idle", () -> unpublished() == 0);

        assertThat(gauge()).isZero();
    }

    private record Row(long id, UUID eventId, UUID transferId) {
    }

    private static Row commitOutboxRow() throws SQLException {
        try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
            app.setAutoCommit(false);
            UUID transferId = LedgerFixture.insertBalancedTransfer(app, 10);
            Row row = insertOutboxRow(app, transferId);
            app.commit();
            return row;
        }
    }

    private static Row insertOutboxRow(Connection app, UUID transferId) throws SQLException {
        try (PreparedStatement ps = app.prepareStatement("""
                INSERT INTO ledger.outbox (event_id, transfer_id, event_type, payload)
                SELECT g.e, t.id, 'TransferPosted',
                       jsonb_build_object('eventId', g.e, 'eventType', 'TransferPosted', 'version', 1,
                                          'transferId', t.id, 'debitAccountId', t.debit_account_id,
                                          'creditAccountId', t.credit_account_id, 'amount', t.amount,
                                          'currency', t.currency, 'reference', t.reference,
                                          'postedAt', to_char(t.posted_at AT TIME ZONE 'UTC',
                                                              'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'))
                FROM (SELECT uuidv7() AS e) g, ledger.transfer t
                WHERE t.id = ?
                RETURNING id, event_id""")) {
            ps.setObject(1, transferId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Row(rs.getLong(1), rs.getObject(2, UUID.class), transferId);
            }
        }
    }

    private static void awaitPublished(List<Row> rows) {
        awaitTrue(rows.size() + " rows published", () -> publishedCount(rows) == rows.size());
    }

    private static long publishedCount(List<Row> rows) {
        long[] ids = rows.stream().mapToLong(Row::id).toArray();
        return queryLong("SELECT count(*) FROM ledger.outbox WHERE published_at IS NOT NULL AND id = ANY(?)", ids);
    }

    private static long unpublished() {
        return queryLong("SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL", null);
    }

    private static String storedPayload(long id) {
        try (Connection c = LedgerlinePostgres.connect("ledgerline_checker");
             PreparedStatement ps = c.prepareStatement("SELECT payload::text FROM ledger.outbox WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long queryLong(String sql, long[] ids) {
        try (Connection c = LedgerlinePostgres.connect("ledgerline_checker");
             PreparedStatement ps = c.prepareStatement(sql)) {
            if (ids != null) {
                ps.setArray(1, c.createArrayOf("bigint", Arrays.stream(ids).boxed().toArray()));
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private double gauge() {
        String body = new ApiClient(port).get("/actuator/prometheus").body();
        return body.lines()
                .filter(line -> line.startsWith("ledgerline_outbox_unpublished"))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("ledgerline_outbox_unpublished not exported"));
    }

    /** Every record on the topic for these rows, by the event-id header, read from the beginning. */
    private static Map<UUID, List<ConsumerRecord<String, String>>> recordsFor(List<Row> rows) {
        Set<UUID> wanted = new HashSet<>(rows.stream().map(Row::eventId).toList());
        Map<UUID, List<ConsumerRecord<String, String>>> found = new HashMap<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, LedgerlineKafka.bootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false))) {
            List<TopicPartition> partitions = new ArrayList<>();
            for (int p = 0; p < TransferPostedTopic.PARTITIONS; p++) {
                partitions.add(new TopicPartition(TransferPostedTopic.NAME, p));
            }
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            long deadline = System.nanoTime() + PUBLISH_WAIT.toNanos();
            while (partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("Could not read the topic to its end");
                }
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                    // Other test classes put records without this header on the shared topic.
                    if (record.headers().lastHeader("event-id") == null) {
                        continue;
                    }
                    UUID eventId = UUID.fromString(header(record, "event-id"));
                    if (wanted.contains(eventId)) {
                        found.computeIfAbsent(eventId, k -> new ArrayList<>()).add(record);
                    }
                }
            }
        }
        return found;
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    private static Set<String> topicNames(Admin admin) {
        try {
            return admin.listTopics().names().get();
        } catch (Exception e) {
            return Set.of();
        }
    }

    private static void awaitTrue(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + PUBLISH_WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
