package ledgerline.transfer;

import static ledgerline.transfer.PostingFixture.fundedAccount;
import static ledgerline.transfer.PostingFixture.hash;
import static ledgerline.transfer.PostingFixture.id;
import static ledgerline.transfer.PostingFixture.key;
import static ledgerline.transfer.PostingFixture.usd;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import ledgerline.account.AccountService;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Posting step 11: every new transfer writes one outbox row in the posting transaction, and nothing else does. */
class OutboxWriteIT extends PostgresIntegrationTest {

    @Autowired
    PostingService posting;

    @Autowired
    AccountService accounts;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    MeterRegistry meters;

    @Test
    void aPostedTransferHasOneUnpublishedOutboxRowWithTheEventPayload() {
        String debit = fundedAccount(accounts, posting, 5000);
        String credit = fundedAccount(accounts, posting, 0);
        TransferRequest request = new TransferRequest(debit, credit, 1250, "USD", "inv-77");

        PostingOutcome.Posted posted = (PostingOutcome.Posted) posting.post(key(), hash(request), request);

        List<Map<String, Object>> rows = outboxRows(posted.transfer().id());
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.getFirst();
        assertThat(row.get("event_type")).isEqualTo("TransferPosted");
        assertThat(row.get("published_at")).isNull();
        JsonNode payload = json.readTree((String) row.get("payload"));
        JsonNode body = json.readTree(posted.response().body());
        assertThat(payload.propertyNames()).containsExactlyInAnyOrder("eventId", "eventType", "version",
                "transferId", "debitAccountId", "creditAccountId", "amount", "currency", "reference", "postedAt");
        assertThat(payload.get("eventId").asString()).isEqualTo(row.get("event_id").toString());
        assertThat(payload.get("eventType").asString()).isEqualTo("TransferPosted");
        assertThat(payload.get("version").asInt()).isEqualTo(1);
        assertThat(payload.get("amount").isIntegralNumber()).isTrue();
        for (String field : List.of("transferId", "debitAccountId", "creditAccountId", "amount", "currency",
                "reference", "postedAt")) {
            assertThat(payload.get(field)).as(field).isEqualTo(body.get(field));
        }
    }

    @Test
    void anAbsentReferenceIsNullInThePayload() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);

        PostingOutcome.Posted posted = (PostingOutcome.Posted) PostingFixture.post(posting, usd(debit, credit, 10));

        JsonNode payload = json.readTree((String) outboxRows(posted.transfer().id()).getFirst().get("payload"));
        assertThat(payload.has("reference")).isTrue();
        assertThat(payload.get("reference").isNull()).isTrue();
        assertThat(payload.get("postedAt").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    }

    @Test
    void aRejectedTransferWritesNoOutboxRow() {
        String debit = fundedAccount(accounts, posting, 50);
        String credit = fundedAccount(accounts, posting, 0);
        long before = outboxCount();
        double postedBefore = postedCount();

        PostingOutcome outcome = PostingFixture.post(posting, usd(debit, credit, 80));

        assertThat(outcome).isInstanceOf(PostingOutcome.Rejected.class);
        assertThat(outboxCount()).isEqualTo(before);
        assertThat(postedCount()).isEqualTo(postedBefore);
    }

    @Test
    void aReplayOrAReusedKeyWritesNoOutboxRowAndIsNotCounted() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);
        String key = key();
        TransferRequest request = usd(debit, credit, 30);
        double postedBefore = postedCount();
        PostingOutcome.Posted first = (PostingOutcome.Posted) posting.post(key, hash(request), request);
        long afterFirst = outboxCount();

        PostingOutcome replay = posting.post(key, hash(request), request);
        TransferRequest other = usd(debit, credit, 31);
        PostingOutcome reused = posting.post(key, hash(other), other);

        assertThat(replay).isInstanceOf(PostingOutcome.Replayed.class);
        assertThat(reused).isInstanceOf(PostingOutcome.KeyReused.class);
        assertThat(outboxCount()).isEqualTo(afterFirst);
        assertThat(outboxRows(first.transfer().id())).hasSize(1);
        assertThat(postedCount()).isEqualTo(postedBefore + 1);
    }

    @Test
    void everyTransferPostedHasExactlyOneOutboxRow() {
        String funding = id("funding");
        accounts.open(funding, "USD", true);
        String target = fundedAccount(accounts, posting, 0);
        double postedBefore = postedCount();

        for (int i = 0; i < 5; i++) {
            PostingFixture.post(posting, usd(funding, target, 1 + i));
        }

        assertThat(jdbc.sql("""
                        SELECT count(*) FROM ledger.transfer t
                        WHERE t.credit_account_id = :target
                          AND (SELECT count(*) FROM ledger.outbox o WHERE o.transfer_id = t.id) <> 1""")
                .param("target", target)
                .query(Long.class)
                .single()).isZero();
        assertThat(postedCount()).isEqualTo(postedBefore + 5);
    }

    private List<Map<String, Object>> outboxRows(UUID transferId) {
        return jdbc.sql("""
                        SELECT event_id, event_type, payload::text AS payload, published_at
                        FROM ledger.outbox WHERE transfer_id = :id""")
                .param("id", transferId)
                .query()
                .listOfRows();
    }

    private long outboxCount() {
        return jdbc.sql("SELECT count(*) FROM ledger.outbox").query(Long.class).single();
    }

    private double postedCount() {
        return meters.get("ledgerline.transfers.posted").counter().count();
    }
}
