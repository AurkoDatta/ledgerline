package ledgerline.consumer;

import static ledgerline.consumer.ConsumerTestSupport.activityRows;
import static ledgerline.consumer.ConsumerTestSupport.awaitTrue;
import static ledgerline.consumer.ConsumerTestSupport.count;
import static ledgerline.consumer.ConsumerTestSupport.eventCount;
import static ledgerline.consumer.ConsumerTestSupport.inboxRows;
import static ledgerline.consumer.ConsumerTestSupport.net;
import static ledgerline.consumer.ConsumerTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;

import ledgerline.consumer.ConsumerTestSupport.Event;
import ledgerline.support.ApiClient;
import ledgerline.support.LedgerlinePostgres;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

class InboxConsumerIT extends ConsumerIntegrationTest {

    @LocalServerPort
    int port;

    @Test
    void appliesAnEventOnceAndARedeliveryIsANoOp() {
        Event event = Event.random(700);
        send(event);
        awaitTrue("effect applied", () -> activityRows(event.eventId()) == 2);
        double duplicatesBefore = duplicatesSkipped();

        send(event);
        send(event);
        awaitTrue("two duplicates skipped", () -> duplicatesSkipped() >= duplicatesBefore + 2);

        assertThat(activityRows(event.eventId())).isEqualTo(2);
        assertThat(inboxRows(event.eventId())).isEqualTo(1);
        assertThat(net(event.debit())).isEqualTo(-700);
        assertThat(net(event.credit())).isEqualTo(700);
        assertThat(eventCount(event.debit())).isEqualTo(1);
        assertThat(eventCount(event.credit())).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM downstream.account_activity
                WHERE event_id = ? AND ((account_id LIKE 'd-%' AND signed_amount = -700)
                                     OR (account_id LIKE 'c-%' AND signed_amount = 700))""", event.eventId()))
                .isEqualTo(2);
    }

    @Test
    void aPoisonRecordGoesToDeadLetterAndDoesNotBlockItsPartition() {
        UUID poisonId = UUID.randomUUID();
        byte[] poison = ("not json " + poisonId).getBytes(StandardCharsets.UTF_8);
        byte[] headerless = ("{\"no\":\"header\",\"id\":\"" + UUID.randomUUID() + "\"}").getBytes(StandardCharsets.UTF_8);
        Event after = Event.random(5);

        send("k", poisonId, poison, 0);
        send("k", null, headerless, 0);
        ConsumerTestSupport.send("k", after.eventId(), after.payload().getBytes(StandardCharsets.UTF_8), 0);

        awaitTrue("event after the poison applied", () -> activityRows(after.eventId()) == 2);
        assertThat(count("SELECT count(*) FROM downstream.dead_letter WHERE raw_value = ? AND partition = 0", poison))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM downstream.dead_letter WHERE raw_value = ?", headerless)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM downstream.dead_letter WHERE raw_value = ? AND error LIKE '%JSON%'",
                poison)).isEqualTo(1);
        assertThat(inboxRows(poisonId)).isEqualTo(1);
    }

    @Test
    void aRecordTheDatabaseRefusesGoesToDeadLetterAndDoesNotBlockItsPartition() {
        // Parses as a valid event, but Postgres cannot store the timestamp: no retry can ever apply it.
        Event refused = Event.random(9);
        byte[] value = refused.payload().replace("2026-12-01T10:00:00.123Z", "+999999999-12-31T23:59:59Z")
                .getBytes(StandardCharsets.UTF_8);
        Event after = Event.random(4);

        send(refused.transferId().toString(), refused.eventId(), value, 1);
        send(after.transferId().toString(), after.eventId(), after.payload().getBytes(StandardCharsets.UTF_8), 1);

        awaitTrue("event after the refused one applied", () -> activityRows(after.eventId()) == 2);
        assertThat(activityRows(refused.eventId())).isZero();
        assertThat(inboxRows(refused.eventId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM downstream.dead_letter WHERE raw_value = ? AND error LIKE '22%'",
                value)).isEqualTo(1);
    }

    @Test
    void aRefusedRecordWithoutAnEventIdHeaderGetsItsInboxRowFromThePayload() {
        Event refused = Event.random(11);
        byte[] value = refused.payload().replace("2026-12-01T10:00:00.123Z", "+999999999-12-31T23:59:59Z")
                .getBytes(StandardCharsets.UTF_8);
        Event after = Event.random(6);

        send(refused.transferId().toString(), null, value, 2);
        send(after.transferId().toString(), after.eventId(), after.payload().getBytes(StandardCharsets.UTF_8), 2);

        awaitTrue("event after the refused one applied", () -> activityRows(after.eventId()) == 2);
        assertThat(inboxRows(refused.eventId())).as("inbox row keyed by the payload's eventId").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM downstream.dead_letter WHERE raw_value = ?", value)).isEqualTo(1);
    }

    /**
     * A batch with a duplicate, a record the database refuses and a new event: the refusal forces the
     * record-by-record pass, and a lock makes the new event fail it several times before it finishes.
     * Duplicates must be counted once, for the pass that finishes, not once per attempt.
     */
    @Test
    void duplicatesAreCountedOnlyForTheRecordByRecordPassThatFinishes() throws Exception {
        Event seen = Event.random(3);
        send(seen);
        awaitTrue("first delivery applied", () -> activityRows(seen.eventId()) == 2);
        Event refused = Event.random(4);
        byte[] refusedValue = refused.payload().replace("2026-12-01T10:00:00.123Z", "+999999999-12-31T23:59:59Z")
                .getBytes(StandardCharsets.UTF_8);
        Event fresh = Event.random(5);
        double before = duplicatesSkipped();

        try (Connection owner = LedgerlinePostgres.connect("ledgerline_owner");
             Statement st = owner.createStatement()) {
            owner.setAutoCommit(false);
            // The new event's totals upsert waits on this lock and hits the consumer's 5 s statement timeout,
            // a transient error that stops each record-by-record pass after the duplicate was seen.
            st.execute("LOCK TABLE downstream.account_totals IN ACCESS EXCLUSIVE MODE");
            ConsumerTestSupport.sendTogether(0,
                    new ConsumerTestSupport.Outgoing(seen.transferId().toString(), seen.eventId(),
                            seen.payload().getBytes(StandardCharsets.UTF_8)),
                    new ConsumerTestSupport.Outgoing(refused.transferId().toString(), refused.eventId(), refusedValue),
                    new ConsumerTestSupport.Outgoing(fresh.transferId().toString(), fresh.eventId(),
                            fresh.payload().getBytes(StandardCharsets.UTF_8)));
            ConsumerTestSupport.pause(Duration.ofSeconds(12));
            assertThat(activityRows(fresh.eventId())).as("blocked while the lock is held").isZero();
            owner.commit();
        }

        awaitTrue("the new event applied", () -> activityRows(fresh.eventId()) == 2);
        // The pass that finished skipped the earlier event and, on its retry, the refused one whose inbox
        // row the first pass already wrote: two duplicates, however many passes failed before it.
        assertThat(duplicatesSkipped() - before).isEqualTo(2.0);
        assertThat(activityRows(seen.eventId())).isEqualTo(2);
    }

    @Test
    void aDatabaseErrorRollsBackAndTheBatchIsRetriedFromItsFirstOffset() throws Exception {
        Event event = Event.random(42);
        try (Connection owner = LedgerlinePostgres.connect("ledgerline_owner");
             Statement st = owner.createStatement()) {
            owner.setAutoCommit(false);
            // Longer than the consumer role's 5 s statement_timeout, so its batch fails at least once.
            st.execute("LOCK TABLE downstream.account_totals IN ACCESS EXCLUSIVE MODE");
            send(event);
            ConsumerTestSupport.pause(Duration.ofSeconds(7));
            assertThat(activityRows(event.eventId())).isZero();
            assertThat(inboxRows(event.eventId())).isZero();
            owner.commit();
        }

        awaitTrue("effect applied after the lock is released", () -> activityRows(event.eventId()) == 2);
        assertThat(inboxRows(event.eventId())).isEqualTo(1);
        assertThat(net(event.credit())).isEqualTo(42);
        assertThat(eventCount(event.credit())).isEqualTo(1);
    }

    @Test
    void exportsTheDuplicatesCounterAndTheKafkaLagMetric() {
        Event event = Event.random(1);
        send(event);
        awaitTrue("applied", () -> activityRows(event.eventId()) == 2);

        String metrics = new ApiClient(port).get("/actuator/prometheus").body();

        assertThat(metrics).containsPattern("(?m)^ledgerline_consumer_duplicates_skipped_total ");
        assertThat(metrics).containsPattern("(?m)^kafka_consumer_fetch_manager_records_lag_max\\{");
    }
}
