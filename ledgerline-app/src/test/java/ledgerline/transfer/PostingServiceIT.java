package ledgerline.transfer;

import static ledgerline.transfer.PostingFixture.fundedAccount;
import static ledgerline.transfer.PostingFixture.hash;
import static ledgerline.transfer.PostingFixture.id;
import static ledgerline.transfer.PostingFixture.key;
import static ledgerline.transfer.PostingFixture.usd;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import ledgerline.account.AccountService;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PostingServiceIT extends PostgresIntegrationTest {

    @Autowired
    PostingService posting;

    @Autowired
    AccountService accounts;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    @Test
    void postsABalancedTransferWithEntriesBalancesAndKeyRow() {
        String debit = id("funding");
        String credit = id("acct");
        accounts.open(debit, "USD", true);
        accounts.open(credit, "USD", false);
        String key = key();
        TransferRequest request = new TransferRequest(debit, credit, 1250, "USD", "inv-77");

        PostingOutcome outcome = posting.post(key, hash(request), request);

        assertThat(outcome).isInstanceOf(PostingOutcome.Posted.class);
        Transfer transfer = ((PostingOutcome.Posted) outcome).transfer();
        assertThat(entries(transfer.id())).containsExactly(
                Map.of("account_id", debit, "direction", "D", "amount", 1250L, "account_seq", 1L,
                        "balance_after", -1250L),
                Map.of("account_id", credit, "direction", "C", "amount", 1250L, "account_seq", 1L,
                        "balance_after", 1250L));
        assertThat(accounts.find(debit).orElseThrow().balance()).isEqualTo(-1250);
        assertThat(accounts.find(credit).orElseThrow().balance()).isEqualTo(1250);
        assertThat(accounts.find(credit).orElseThrow().entrySeq()).isEqualTo(1);
        assertThat(keyRow(key)).containsEntry("response_status", 201).containsEntry("transfer_id", transfer.id());
    }

    @Test
    void storesThePostedBodyInTheContractShape() {
        String credit = id("acct");
        String debit = id("funding");
        accounts.open(debit, "USD", true);
        accounts.open(credit, "USD", false);
        String key = key();
        TransferRequest request = new TransferRequest(debit, credit, 700, "USD", "inv-1");

        PostingOutcome.Posted posted = (PostingOutcome.Posted) posting.post(key, hash(request), request);

        assertThat(posted.response().status()).isEqualTo(201);
        assertThat(posted.response().body()).isEqualTo(keyRow(key).get("body"));
        JsonNode body = json.readTree(posted.response().body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("transferId", "idempotencyKey",
                "debitAccountId", "creditAccountId", "amount", "currency", "reference", "status", "postedAt");
        assertThat(body.get("transferId").asString()).isEqualTo(posted.transfer().id().toString());
        assertThat(body.get("idempotencyKey").asString()).isEqualTo(key);
        assertThat(body.get("amount").asLong()).isEqualTo(700);
        assertThat(body.get("reference").asString()).isEqualTo("inv-1");
        assertThat(body.get("status").asString()).isEqualTo("posted");
    }

    @Test
    void rejectsAMissingDebitAccount() {
        String credit = fundedAccount(accounts, posting, 0);
        assertRejectedAndStored(usd(id("missing"), credit, 10), RejectionCode.ACCOUNT_NOT_FOUND);
    }

    @Test
    void rejectsAMissingCreditAccount() {
        String debit = fundedAccount(accounts, posting, 100);
        assertRejectedAndStored(usd(debit, id("missing"), 10), RejectionCode.ACCOUNT_NOT_FOUND);
    }

    @Test
    void rejectsAccountsInDifferentCurrencies() {
        String debit = fundedAccount(accounts, posting, 100);
        String euro = id("eur");
        accounts.open(euro, "EUR", false);
        assertRejectedAndStored(usd(debit, euro, 10), RejectionCode.CURRENCY_MISMATCH);
    }

    @Test
    void rejectsARequestCurrencyThatDiffersFromTheAccounts() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);
        assertRejectedAndStored(new TransferRequest(debit, credit, 10, "EUR", null), RejectionCode.CURRENCY_MISMATCH);
    }

    @Test
    void rejectsADebitAboveTheBalanceOfANonOverdraftAccount() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);
        assertRejectedAndStored(usd(debit, credit, 101), RejectionCode.INSUFFICIENT_FUNDS);
        assertThat(accounts.find(debit).orElseThrow().balance()).isEqualTo(100);
    }

    @Test
    void allowsADebitOfExactlyTheBalance() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);

        assertThat(PostingFixture.post(posting, usd(debit, credit, 100))).isInstanceOf(PostingOutcome.Posted.class);
        assertThat(accounts.find(debit).orElseThrow().balance()).isZero();
    }

    @Test
    void aStoredRejectionIsReplayedEvenAfterFundsArrive() {
        String debit = fundedAccount(accounts, posting, 50);
        String credit = fundedAccount(accounts, posting, 0);
        String key = key();
        TransferRequest request = usd(debit, credit, 80);
        PostingOutcome.Rejected first = (PostingOutcome.Rejected) posting.post(key, hash(request), request);

        String funding = id("funding");
        accounts.open(funding, "USD", true);
        PostingFixture.post(posting, usd(funding, debit, 1000));
        PostingOutcome retry = posting.post(key, hash(request), request);

        assertThat(retry).isEqualTo(new PostingOutcome.Replayed(first.response()));
        assertThat(transferCount(key)).isZero();
    }

    @Test
    void aPostedTransferIsReplayedWithTheSameResponse() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);
        String key = key();
        TransferRequest request = usd(debit, credit, 30);
        PostingOutcome.Posted first = (PostingOutcome.Posted) posting.post(key, hash(request), request);

        PostingOutcome retry = posting.post(key, hash(request), request);

        assertThat(retry).isEqualTo(new PostingOutcome.Replayed(first.response()));
        assertThat(transferCount(key)).isEqualTo(1);
        assertThat(accounts.find(debit).orElseThrow().balance()).isEqualTo(70);
    }

    @Test
    void theSameKeyWithAnotherRequestIsReportedAndWritesNothing() {
        String debit = fundedAccount(accounts, posting, 100);
        String credit = fundedAccount(accounts, posting, 0);
        String key = key();
        TransferRequest original = usd(debit, credit, 30);
        posting.post(key, hash(original), original);
        TransferRequest other = usd(debit, credit, 31);

        assertThat(posting.post(key, hash(other), other)).isInstanceOf(PostingOutcome.KeyReused.class);
        assertThat(transferCount(key)).isEqualTo(1);
        assertThat(accounts.find(debit).orElseThrow().balance()).isEqualTo(70);
    }

    @Test
    void refusesATransferToTheSameAccount() {
        String account = fundedAccount(accounts, posting, 100);
        assertThatThrownBy(() -> PostingFixture.post(posting, usd(account, account, 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void assertRejectedAndStored(TransferRequest request, RejectionCode expected) {
        String key = key();

        PostingOutcome outcome = posting.post(key, hash(request), request);

        assertThat(outcome).isInstanceOf(PostingOutcome.Rejected.class);
        PostingOutcome.Rejected rejected = (PostingOutcome.Rejected) outcome;
        assertThat(rejected.code()).isEqualTo(expected);
        assertThat(rejected.response().status()).isEqualTo(422);
        assertThat(transferCount(key)).isZero();
        Map<String, Object> row = keyRow(key);
        assertThat(row).containsEntry("response_status", 422);
        assertThat(row.get("transfer_id")).isNull();
        assertThat(row.get("body")).isEqualTo(rejected.response().body());
        JsonNode body = json.readTree(rejected.response().body());
        assertThat(body.get("status").asInt()).isEqualTo(422);
        assertThat(body.get("code").asString()).isEqualTo(expected.name());
        assertThat(body.get("outcome").asString()).isEqualTo("not_applied");
        assertThat(body.has("type")).isTrue();
        assertThat(body.has("title")).isTrue();
    }

    private List<Map<String, Object>> entries(UUID transferId) {
        return jdbc.sql("""
                        SELECT account_id, direction, amount, account_seq, balance_after
                        FROM ledger.entry WHERE transfer_id = :id ORDER BY direction DESC""")
                .param("id", transferId)
                .query()
                .listOfRows();
    }

    private Map<String, Object> keyRow(String key) {
        return jdbc.sql("""
                        SELECT response_status::int AS response_status, transfer_id, response_body::text AS body
                        FROM ledger.idempotency_key WHERE key = :key""")
                .param("key", key)
                .query()
                .singleRow();
    }

    private long transferCount(String key) {
        return jdbc.sql("SELECT count(*) FROM ledger.transfer WHERE idempotency_key = :key")
                .param("key", key)
                .query(Long.class)
                .single();
    }
}
