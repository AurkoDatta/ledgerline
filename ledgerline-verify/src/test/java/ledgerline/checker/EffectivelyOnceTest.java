package ledgerline.checker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ledgerline.support.DeliveryFixture;
import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EffectivelyOnceTest extends CheckerTestBase {

    private static final String ID = "I6-effectively-once";

    @BeforeEach
    void deliver() {
        DeliveryFixture.deliverAll();
    }

    private CheckResult i6() {
        return new I6EffectivelyOnce().check(new CheckContext(ScratchLedger.checkerDataSource(),
                Optional.of(ScratchLedger.checkerDataSource()), null, RunInfo.unnamed()));
    }

    private CheckResult failing(String subCheck) {
        CheckResult result = i6();
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation(subCheck)).as(subCheck + " in " + result.stats()).isTrue();
        return result;
    }

    @Test
    void passesOnCleanDeliveryAndReportsStats() {
        CheckResult result = i6();

        assertThat(result.invariantId()).isEqualTo(ID);
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.violations()).isZero();
        assertThat(result.examined()).isEqualTo(4);
        assertThat(result.stats()).containsEntry("outbox_events", 4L).containsEntry("unpublished", 0L)
                .containsEntry("inbox_rows", 4L).containsEntry("activity_rows", 8L)
                .containsEntry("dead_letters", 0L);
    }

    @Test
    void isSkippedWithoutADownstreamDataSource() {
        CheckResult result = new I6EffectivelyOnce().check(new CheckContext(ScratchLedger.checkerDataSource(),
                Optional.empty(), null, RunInfo.unnamed()));

        assertThat(result.status()).isEqualTo(Status.SKIPPED);
    }

    @Test
    void failsWhenATransferHasNoOutboxRow() {
        ScratchLedger.corrupt("DELETE FROM ledger.outbox WHERE transfer_id = '" + transfer1 + "'");

        CheckResult result = failing("I6.outbox-missing");

        assertThat(result.examples()).anyMatch(v -> v.subCheck().equals("I6.outbox-missing")
                && v.subject().equals(transfer1.toString()));
    }

    @Test
    void failsWhenAPayloadFieldDiffersFromTheTransfer() {
        for (String field : List.of("transferId", "debitAccountId", "creditAccountId", "currency", "reference")) {
            ScratchLedger.reset();
            seedAndDeliver();
            ScratchLedger.corrupt("UPDATE ledger.outbox SET payload = jsonb_set(payload, '{" + field
                    + "}', '\"changed\"') WHERE transfer_id = '" + transfer1 + "'");
            failing("I6.outbox-content");
        }
    }

    @Test
    void failsWhenThePayloadAmountDiffers() {
        ScratchLedger.corrupt("UPDATE ledger.outbox SET payload = jsonb_set(payload, '{amount}', '301') "
                + "WHERE transfer_id = '" + transfer1 + "'");

        failing("I6.outbox-content");
    }

    @Test
    void failsWhenThePayloadEventIdDiffersFromTheRow() {
        ScratchLedger.corrupt("UPDATE ledger.outbox SET payload = jsonb_set(payload, '{eventId}', '\""
                + UUID.randomUUID() + "\"') WHERE transfer_id = '" + transfer1 + "'");

        failing("I6.outbox-content");
    }

    @Test
    void failsWhenAnEventIsNotPublished() {
        ScratchLedger.corrupt("UPDATE ledger.outbox SET published_at = NULL WHERE transfer_id = '" + transfer1 + "'");

        CheckResult result = failing("I6.unpublished");

        assertThat(result.stats()).containsEntry("unpublished", 1L);
    }

    @Test
    void failsWhenAnEventHasNoInboxRow() {
        ScratchLedger.corrupt("DELETE FROM downstream.inbox WHERE event_id = "
                + "(SELECT event_id FROM ledger.outbox WHERE transfer_id = '" + transfer1 + "')");

        failing("I6.inbox-missing");
    }

    @Test
    void failsWhenTheInboxRowIsForAnotherConsumer() {
        ScratchLedger.corrupt("UPDATE downstream.inbox SET consumer = 'someone-else' WHERE event_id = "
                + "(SELECT event_id FROM ledger.outbox WHERE transfer_id = '" + transfer1 + "')");

        failing("I6.inbox-missing");
    }

    @Test
    void failsWhenAnInboxRowHasNoOutboxEvent() {
        ScratchLedger.corrupt("INSERT INTO downstream.inbox (consumer, event_id, topic, partition, kafka_offset) "
                + "VALUES ('ledgerline-downstream', '" + UUID.randomUUID() + "', 't', 0, 99)");

        failing("I6.inbox-orphan");
    }

    @Test
    void failsWhenAnEventHasFewerThanTwoEffects() {
        ScratchLedger.corrupt("DELETE FROM downstream.account_activity WHERE id = "
                + "(SELECT min(id) FROM downstream.account_activity WHERE transfer_id = '" + transfer1 + "')");

        failing("I6.effect-missing");
    }

    @Test
    void failsWhenAnEventHasMoreThanTwoEffects() {
        // what a redelivery would do without an inbox: the same effect applied again
        ScratchLedger.corrupt("INSERT INTO downstream.account_activity "
                + "(event_id, transfer_id, account_id, signed_amount, posted_at) "
                + "SELECT event_id, transfer_id, account_id, signed_amount, posted_at "
                + "FROM downstream.account_activity WHERE transfer_id = '" + transfer1 + "'");

        CheckResult result = failing("I6.effect-duplicate");

        assertThat(result.hasViolation("I6.inbox-missing")).isFalse();
    }

    @Test
    void failsWhenAnEventHasOneExtraEffectRow() {
        ScratchLedger.corrupt("INSERT INTO downstream.account_activity "
                + "(event_id, transfer_id, account_id, signed_amount, posted_at) "
                + "SELECT event_id, transfer_id, account_id, signed_amount, posted_at "
                + "FROM downstream.account_activity WHERE transfer_id = '" + transfer1 + "' "
                + "ORDER BY id LIMIT 1");

        failing("I6.effect-duplicate");
    }

    @Test
    void failsWhenTotalsExistForAnAccountTheLedgerDoesNotHave() {
        ScratchLedger.corrupt("INSERT INTO downstream.account_totals (account_id, net, event_count) "
                + "VALUES ('ghost', 5, 1)");

        CheckResult result = failing("I6.totals-mismatch");

        assertThat(result.examples()).anyMatch(v -> v.subject().equals("ghost"));
    }

    @Test
    void failsOnAnEffectRowForAnEventThatIsInNoOutboxRow() {
        // an effect for an unknown event whose totals were never bumped: only this sub-check can see it
        ScratchLedger.corrupt("INSERT INTO downstream.account_activity "
                + "(event_id, transfer_id, account_id, signed_amount, posted_at) "
                + "VALUES ('" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "', 'A', 7, now())");

        CheckResult result = failing("I6.orphan-effect");

        assertThat(result.hasViolation("I6.totals-mismatch")).isFalse();
        assertThat(result.examples()).anyMatch(v -> v.subCheck().equals("I6.orphan-effect")
                && v.subject().equals(newestActivityId()));
    }

    @Test
    void everyOrphanEffectRowIsCounted() {
        for (int i = 0; i < 3; i++) {
            ScratchLedger.corrupt("INSERT INTO downstream.account_activity "
                    + "(event_id, transfer_id, account_id, signed_amount, posted_at) "
                    + "VALUES ('" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "', 'B', 1, now())");
        }

        CheckResult result = failing("I6.orphan-effect");

        assertThat(result.stats()).containsEntry("violations.I6.orphan-effect", 3L);
    }

    /**
     * Postgres sorts uuid as unsigned bytes, Java's UUID.compareTo as signed longs. An event id with the
     * top bit set, next to an orphan just below it in database order, is matched only if the merge
     * uses the database's order.
     */
    @Test
    void eventIdsWithTheTopBitSetAreMatchedInDatabaseOrder() {
        String high = "ffffffff-0000-7000-8000-000000000001";
        String below = "7fffffff-ffff-7fff-bfff-ffffffffffff";
        String event = "(SELECT event_id FROM ledger.outbox WHERE transfer_id = '" + transfer1 + "')";
        ScratchLedger.corrupt("UPDATE downstream.inbox SET event_id = '" + high + "' WHERE event_id = " + event);
        ScratchLedger.corrupt("UPDATE downstream.account_activity SET event_id = '" + high + "' WHERE event_id = "
                + event);
        ScratchLedger.corrupt("UPDATE ledger.outbox SET event_id = '" + high + "', payload = payload || "
                + "jsonb_build_object('eventId', '" + high + "') WHERE transfer_id = '" + transfer1 + "'");
        ScratchLedger.corrupt("INSERT INTO downstream.inbox (consumer, event_id, topic, partition, kafka_offset) "
                + "VALUES ('ledgerline-downstream', '" + below + "', 't', 0, 99)");

        CheckResult result = failing("I6.inbox-orphan");

        assertThat(I6EventMerge.POSTGRES_ORDER.compare(UUID.fromString(below), UUID.fromString(high))).isNegative();
        assertThat(UUID.fromString(below).compareTo(UUID.fromString(high))).isPositive();
        assertThat(result.stats()).containsEntry("violations.I6.inbox-orphan", 1L);
        assertThat(result.violations()).isEqualTo(1);
        assertThat(result.examples()).containsExactly(new Violation("I6.inbox-orphan", below));
    }

    @Test
    void failsWhenTheEffectsAreNotTheDebitAndCredit() {
        ScratchLedger.corrupt("UPDATE downstream.account_activity SET signed_amount = -signed_amount "
                + "WHERE transfer_id = '" + transfer1 + "'");

        failing("I6.effect-mismatch");
    }

    @Test
    void failsWhenAnEffectIsOnTheWrongAccount() {
        ScratchLedger.corrupt("UPDATE downstream.account_activity SET account_id = 'F' WHERE id = "
                + "(SELECT min(id) FROM downstream.account_activity WHERE transfer_id = '" + transfer1 + "')");

        failing("I6.effect-mismatch");
    }

    @Test
    void failsWhenATotalsNetDiffersFromTheBalance() {
        ScratchLedger.corrupt("UPDATE downstream.account_totals SET net = net + 1 WHERE account_id = 'A'");

        CheckResult result = failing("I6.totals-mismatch");

        assertThat(result.examples()).anyMatch(v -> v.subject().equals("A"));
    }

    @Test
    void failsWhenAnEventCountDiffersFromTheEntrySequence() {
        ScratchLedger.corrupt("UPDATE downstream.account_totals SET event_count = event_count + 1 "
                + "WHERE account_id = 'B'");

        failing("I6.totals-mismatch");
    }

    @Test
    void aMissingTotalsRowCountsAsZero() {
        ScratchLedger.corrupt("DELETE FROM downstream.account_totals WHERE account_id = 'A'");

        failing("I6.totals-mismatch");
    }

    @Test
    void failsOnAnyDeadLetter() {
        ScratchLedger.corrupt("INSERT INTO downstream.dead_letter (topic, partition, kafka_offset, raw_value, error) "
                + "VALUES ('ledger.transfer-posted.v1', 0, 7, '\\x00', 'bad record')");

        CheckResult result = failing("I6.dead-letter");

        assertThat(result.stats()).containsEntry("dead_letters", 1L);
    }

    @Test
    void anUnpostedLedgerWithNothingDeliveredFailsEveryDeliveryCheck() {
        ScratchLedger.reset();
        ScratchLedger.createAccount("F", true);
        ScratchLedger.createAccount("A", false);
        ScratchLedger.post("m-A", "F", "A", 1000);

        CheckResult result = i6();

        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I6.outbox-missing")).isTrue();
        assertThat(result.hasViolation("I6.totals-mismatch")).isTrue();
    }

    @Test
    void invariantsAllHoldsEveryInvariantInOrderAndPassesOnCleanData() {
        assertThat(Invariants.ALL).extracting(Invariant::id).containsExactly(
                "I1-conservation", "I2-balance", "I3-idempotency", "I4-durability", "I5-indefinite",
                "I6-effectively-once", "I7-derived-balances", "I8-overdraft");
        assertThat(Invariants.STAGE1).extracting(Invariant::id).doesNotContain(ID);

        CheckReport report = Checker.run(new CheckContext(ScratchLedger.checkerDataSource(),
                Optional.of(ScratchLedger.checkerDataSource()), cleanHistory().build(), RunInfo.unnamed()),
                Invariants.ALL);

        assertThat(report.results()).allMatch(r -> r.status() == Status.PASS);
        assertThat(report.passed()).isTrue();
    }

    private void seedAndDeliver() {
        ScratchLedger.createAccount("F", true);
        ScratchLedger.createAccount("A", false);
        ScratchLedger.createAccount("B", false);
        mintA = ScratchLedger.post("m-A", "F", "A", 1000);
        mintB = ScratchLedger.post("m-B", "F", "B", 500);
        transfer1 = ScratchLedger.post("t-1", "A", "B", 300);
        transfer2 = ScratchLedger.post("t-2", "B", "A", 100);
        DeliveryFixture.deliverAll();
    }

    private static String newestActivityId() {
        try (var c = ScratchLedger.checkerDataSource().getConnection();
                var rs = c.createStatement().executeQuery("SELECT max(id) FROM downstream.account_activity")) {
            rs.next();
            return rs.getString(1);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void failsWhenAPayloadFieldIsMissing() {
        for (String field : List.of("transferId", "debitAccountId", "creditAccountId", "currency", "eventId")) {
            ScratchLedger.reset();
            seedAndDeliver();
            ScratchLedger.corrupt("UPDATE ledger.outbox SET payload = payload - '" + field
                    + "' WHERE transfer_id = '" + transfer1 + "'");
            failing("I6.outbox-content");
        }
    }

    @Test
    void failsWhenThePayloadAmountIsNotAnInteger() {
        for (String replacement : List.of("to_jsonb(t.amount::text)", "to_jsonb(t.amount::numeric(20,1))")) {
            ScratchLedger.reset();
            seedAndDeliver();
            ScratchLedger.corrupt("UPDATE ledger.outbox o SET payload = jsonb_set(o.payload, '{amount}', "
                    + replacement + ") FROM ledger.transfer t WHERE t.id = o.transfer_id AND t.id = '"
                    + transfer1 + "'");
            failing("I6.outbox-content");
        }
    }

    @Test
    void passesWhenTheTwoEffectRowsAreInCreditThenDebitOrder() {
        ScratchLedger.corrupt("WITH moved AS (DELETE FROM downstream.account_activity WHERE id = "
                + "(SELECT min(id) FROM downstream.account_activity WHERE transfer_id = '" + transfer1 + "') "
                + "RETURNING event_id, transfer_id, account_id, signed_amount, posted_at) "
                + "INSERT INTO downstream.account_activity (event_id, transfer_id, account_id, signed_amount, posted_at) "
                + "SELECT event_id, transfer_id, account_id, signed_amount, posted_at FROM moved");

        CheckResult result = i6();

        assertThat(result.status()).as(result.stats().toString()).isEqualTo(Status.PASS);
    }
}
