package ledgerline.consumer;

import static ledgerline.consumer.ConsumerTestSupport.activityRows;
import static ledgerline.consumer.ConsumerTestSupport.awaitTrue;
import static ledgerline.consumer.ConsumerTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;

import ledgerline.consumer.ConsumerTestSupport.Event;
import ledgerline.relay.TransferPostedTopic;
import ledgerline.support.ApiClient;
import ledgerline.support.LedgerlineKafka;
import ledgerline.support.LedgerlinePostgres;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * With commit-offset-first on, the consumer commits its offsets before the database transaction, so
 * a crash between the two would lose the batch: the defect I6 must catch after a consumer kill.
 */
@ActiveProfiles({"consumer", "mutation"})
@TestPropertySource(properties = "ledgerline.mutation.commit-offset-first=true")
class CommitOffsetFirstMutationIT extends ConsumerIntegrationTest {

    @LocalServerPort
    int port;

    @Test
    void offsetsAreCommittedWhileTheDatabaseTransactionIsStillBlocked() throws Exception {
        Event event = Event.random(7);
        TopicPartition partition = new TopicPartition(TransferPostedTopic.NAME, 0);
        try (Connection owner = LedgerlinePostgres.connect("ledgerline_owner");
             Statement st = owner.createStatement();
             Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                     LedgerlineKafka.bootstrapServers()))) {
            owner.setAutoCommit(false);
            st.execute("LOCK TABLE downstream.account_totals IN ACCESS EXCLUSIVE MODE");
            send(event.transferId().toString(), event.eventId(),
                    event.payload().getBytes(StandardCharsets.UTF_8), 0);
            long end = admin.listOffsets(Map.of(partition, OffsetSpec.latest())).all().get().get(partition).offset();

            awaitTrue("offset committed past the event", () -> committed(admin, partition) >= end);
            assertThat(activityRows(event.eventId())).as("effect not yet applied").isZero();
            owner.commit();
        }
        awaitTrue("effect applied once the lock is gone", () -> activityRows(event.eventId()) == 2);
    }

    @Test
    void theSwitchIsShownAtActuatorInfo() {
        assertThat(new ApiClient(port).get("/actuator/info").body()).contains("\"mutations\":[\"commit-offset-first\"]");
    }

    private static long committed(Admin admin, TopicPartition partition) {
        try {
            OffsetAndMetadata offset = admin.listConsumerGroupOffsets(BatchApplier.GROUP_ID)
                    .partitionsToOffsetAndMetadata().get().get(partition);
            return offset == null ? -1 : offset.offset();
        } catch (Exception e) {
            return -1;
        }
    }
}
