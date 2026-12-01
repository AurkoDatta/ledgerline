package ledgerline.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import ledgerline.support.ApiClient;
import ledgerline.support.LedgerlinePostgres;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One test per row of the status table in the transfer API contract (DESIGN.md 3.3), plus the reads. */
class TransferApiIT extends PostgresIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper json;

    ApiClient api;
    String funding;
    String alice;
    String bob;

    @BeforeEach
    void accounts() {
        api = new ApiClient(port);
        funding = open(true);
        alice = open(false);
        bob = open(false);
        assertThat(api.postTransfer(key(), transfer(funding, alice, 1000)).statusCode()).isEqualTo(201);
    }

    @Nested
    class Posted {

        @Test
        void returns201WithTheTransfer() {
            String key = key();

            HttpResponse<String> response = api.postTransfer(key, transfer(alice, bob, 250));

            assertThat(response.statusCode()).isEqualTo(201);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    v -> assertThat(v).startsWith("application/json"));
            assertThat(response.headers().firstValue(TransferController.REPLAYED_HEADER)).isEmpty();
            JsonNode body = json.readTree(response.body());
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("transferId", "idempotencyKey",
                    "debitAccountId", "creditAccountId", "amount", "currency", "reference", "status", "postedAt");
            assertThat(body.get("idempotencyKey").asString()).isEqualTo(key);
            assertThat(body.get("amount").asLong()).isEqualTo(250);
            assertThat(body.get("status").asString()).isEqualTo("posted");
            assertThat(body.get("reference").isNull()).isTrue();
            assertThat(body.get("postedAt").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
            assertThat(balance(alice)).isEqualTo(750);
        }

        @Test
        void aReplayReturnsTheSameStatusAndBodyWithTheReplayHeader() {
            String key = key();
            HttpResponse<String> first = api.postTransfer(key, transfer(alice, bob, 100, "inv-1"));

            HttpResponse<String> replay = api.postTransfer(key, transfer(alice, bob, 100, "inv-1"));

            assertThat(replay.statusCode()).isEqualTo(201);
            assertThat(replay.body()).isEqualTo(first.body());
            assertThat(replay.headers().firstValue(TransferController.REPLAYED_HEADER)).contains("true");
            assertThat(balance(alice)).isEqualTo(900);
        }

        @Test
        void fieldOrderAndWhitespaceDoNotChangeTheRequest() {
            String key = key();
            api.postTransfer(key, transfer(alice, bob, 100));
            String reordered = """
                    {  "amount" : 100, "currency":"USD",
                       "creditAccountId": "%s", "debitAccountId": "%s" }""".formatted(bob, alice);

            HttpResponse<String> replay = api.postTransfer(key, reordered);

            assertThat(replay.statusCode()).isEqualTo(201);
            assertThat(replay.headers().firstValue(TransferController.REPLAYED_HEADER)).contains("true");
        }
    }

    @Nested
    class BadRequest {

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":12.5,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":0,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":1000000000000001,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":5,\"currency\":\"usd\"}",
                "{\"debitAccountId\":\"bad id\",\"creditAccountId\":\"%2$s\",\"amount\":5,\"currency\":\"USD\"}",
                "{\"creditAccountId\":\"%2$s\",\"amount\":5,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":5,\"currency\":\"USD\",\"reference\":\"\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":\"x\",\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":\"100\",\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":1e2,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":100.0,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":-5,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":true,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":null,\"currency\":\"USD\"}",
                "{\"debitAccountId\":\"%1$s\",\"creditAccountId\":\"%2$s\",\"amount\":99999999999999999999999,\"currency\":\"USD\"}",
                "{\"debitAccountId\":",
                "[]"})
        void invalidBodiesAre400ValidationFailedAndStoreNothing(String template) {
            String key = key();

            HttpResponse<String> response = api.postTransfer(key, template.formatted(alice, bob));

            assertProblem(response, 400, "VALIDATION_FAILED", "not_applied");
            assertThat(api.get("/v1/transfers?idempotencyKey=" + key).statusCode()).isEqualTo(404);
        }

        @Test
        void aReferenceLongerThan64CharactersIsRefused() {
            String body = transfer(alice, bob, 5, "r".repeat(65));
            assertProblem(api.postTransfer(key(), body), 400, "VALIDATION_FAILED", "not_applied");
        }

        @Test
        void aMissingIdempotencyKeyIs400() {
            assertProblem(api.postTransfer(null, transfer(alice, bob, 5)), 400, "IDEMPOTENCY_KEY_MISSING",
                    "not_applied");
        }

        @Test
        void aMalformedIdempotencyKeyIs400ValidationFailed() {
            assertProblem(api.postTransfer("has space", transfer(alice, bob, 5)), 400, "VALIDATION_FAILED",
                    "not_applied");
        }

        @Test
        void theSameAccountOnBothSidesIs400SameAccount() {
            assertProblem(api.postTransfer(key(), transfer(alice, alice, 5)), 400, "SAME_ACCOUNT", "not_applied");
            assertThat(balance(alice)).isEqualTo(1000);
        }
    }

    @Nested
    class Unauthorized {

        @Test
        void aMissingApiKeyIs401() {
            HttpResponse<String> response = api.send("POST", "/v1/transfers", transfer(alice, bob, 5),
                    headers("Idempotency-Key", key(), "X-Api-Key", null));
            assertProblem(response, 401, "UNAUTHORIZED", "not_applied");
        }

        @Test
        void aWrongApiKeyIs401AndPostsNothing() {
            HttpResponse<String> response = api.send("POST", "/v1/transfers", transfer(alice, bob, 5),
                    headers("Idempotency-Key", key(), "X-Api-Key", "wrong"));
            assertProblem(response, 401, "UNAUTHORIZED", "not_applied");
            assertThat(balance(alice)).isEqualTo(1000);
        }

        @Test
        void readsNeedTheKeyTooAndTheirProblemHasNoOutcome() {
            assertProblem(api.send("GET", "/v1/accounts/" + alice, null, headers("X-Api-Key", null)), 401,
                    "UNAUTHORIZED", null);
        }

        @Test
        void healthNeedsNoKey() {
            assertThat(api.send("GET", "/actuator/health", null, headers("X-Api-Key", null)).statusCode())
                    .isEqualTo(200);
        }
    }

    @Test
    void theSameKeyWithAnotherBodyIs409AndKeepsTheOriginal() {
        String key = key();
        HttpResponse<String> original = api.postTransfer(key, transfer(alice, bob, 100));

        HttpResponse<String> conflict = api.postTransfer(key, transfer(alice, bob, 101));

        assertProblem(conflict, 409, "IDEMPOTENCY_KEY_REUSED", "not_applied");
        assertThat(api.postTransfer(key, transfer(alice, bob, 100)).body()).isEqualTo(original.body());
        assertThat(balance(alice)).isEqualTo(900);
    }

    @Nested
    class Unprocessable {

        @Test
        void insufficientFundsIs422AndIsReplayedEvenAfterFundsArrive() {
            String key = key();
            HttpResponse<String> first = api.postTransfer(key, transfer(alice, bob, 5000));
            assertProblem(first, 422, "INSUFFICIENT_FUNDS", "not_applied");

            api.postTransfer(key(), transfer(funding, alice, 10_000));
            HttpResponse<String> replay = api.postTransfer(key, transfer(alice, bob, 5000));

            assertThat(replay.statusCode()).isEqualTo(422);
            assertThat(replay.body()).isEqualTo(first.body());
            assertThat(replay.headers().firstValue(TransferController.REPLAYED_HEADER)).contains("true");
            assertThat(balance(bob)).isZero();
        }

        @Test
        void anUnknownAccountIs422AccountNotFound() {
            assertProblem(api.postTransfer(key(), transfer(alice, "nobody-" + UUID.randomUUID(), 5)), 422,
                    "ACCOUNT_NOT_FOUND", "not_applied");
        }

        @Test
        void anotherCurrencyIs422CurrencyMismatch() {
            String body = """
                    {"debitAccountId":"%s","creditAccountId":"%s","amount":5,"currency":"EUR"}"""
                    .formatted(alice, bob);
            assertProblem(api.postTransfer(key(), body), 422, "CURRENCY_MISMATCH", "not_applied");
        }
    }

    @Nested
    class ServiceUnavailable {

        @Test
        void aKeyHeldByAnotherRequestPastTheLockTimeoutIs503KeyInFlight() throws Exception {
            String key = key();
            try (Connection holder = LedgerlinePostgres.connectAsSuperuser();
                 Statement st = holder.createStatement()) {
                st.execute("SELECT pg_advisory_lock(hashtextextended('" + key + "', 0))");

                HttpResponse<String> response = api.postTransfer(key, transfer(alice, bob, 5));

                assertProblem(response, 503, "KEY_IN_FLIGHT", "unknown");
                assertThat(response.headers().firstValue("Retry-After")).contains("1");
            }
            assertThat(api.postTransfer(key, transfer(alice, bob, 5)).statusCode()).isEqualTo(201);
        }

        @Test
        void aRollbackBeforeCommitIs503UnavailableAndStoresNothing() throws Exception {
            String key = key();
            try (Connection holder = LedgerlinePostgres.connectAsSuperuser();
                 Statement st = holder.createStatement()) {
                holder.setAutoCommit(false);
                st.execute("SELECT 1 FROM ledger.account WHERE id = '" + alice + "' FOR UPDATE");

                HttpResponse<String> response = api.postTransfer(key, transfer(alice, bob, 5));

                assertProblem(response, 503, "UNAVAILABLE", "not_applied");
                assertThat(response.headers().firstValue("Retry-After")).contains("1");
                holder.rollback();
            }
            assertThat(api.get("/v1/transfers?idempotencyKey=" + key).statusCode()).isEqualTo(404);
            HttpResponse<String> retry = api.postTransfer(key, transfer(alice, bob, 5));
            assertThat(retry.statusCode()).isEqualTo(201);
            assertThat(retry.headers().firstValue(TransferController.REPLAYED_HEADER)).isEmpty();
        }
    }

    @Nested
    class Reads {

        @Test
        void getByIdReturnsThePostedTransfer() {
            JsonNode posted = json.readTree(api.postTransfer(key(), transfer(alice, bob, 40, "inv-9")).body());

            HttpResponse<String> response = api.get("/v1/transfers/" + posted.get("transferId").asString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json.readTree(response.body())).isEqualTo(posted);
        }

        @Test
        void getByUnknownOrMalformedIdIs404() {
            assertProblem(api.get("/v1/transfers/" + UUID.randomUUID()), 404, "TRANSFER_NOT_FOUND", null);
            assertProblem(api.get("/v1/transfers/not-a-uuid"), 404, "TRANSFER_NOT_FOUND", null);
        }

        @Test
        void getByKeyReturnsAPostedTransfer() {
            String key = key();
            HttpResponse<String> posted = api.postTransfer(key, transfer(alice, bob, 40));

            HttpResponse<String> response = api.get("/v1/transfers?idempotencyKey=" + key);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(posted.body());
        }

        @Test
        void getByKeyReturnsAStoredRejection() {
            String key = key();
            api.postTransfer(key, transfer(alice, bob, 99_999));

            JsonNode body = json.readTree(api.get("/v1/transfers?idempotencyKey=" + key).body());

            assertThat(body.get("idempotencyKey").asString()).isEqualTo(key);
            assertThat(body.get("status").asString()).isEqualTo("rejected");
            assertThat(body.get("code").asString()).isEqualTo("INSUFFICIENT_FUNDS");
            assertThat(body.get("httpStatus").asInt()).isEqualTo(422);
        }

        /** A 404 here must not read as "not applied": the client's own request may still be running. */
        @Test
        void getByUnknownKeyIs404WithNoOutcome() {
            assertProblem(api.get("/v1/transfers?idempotencyKey=" + key()), 404, "TRANSFER_NOT_FOUND", null);
        }

        @Test
        void aMalformedKeyOnTheReadIs400WithNoOutcome() {
            assertProblem(api.get("/v1/transfers?idempotencyKey=has%20space"), 400, "VALIDATION_FAILED", null);
        }
    }

    /** {@code outcome} null means the body must not have the field, as for every read. */
    private void assertProblem(HttpResponse<String> response, int status, String code, String outcome) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                v -> assertThat(v).startsWith("application/problem+json"));
        JsonNode body = json.readTree(response.body());
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("code").asString()).isEqualTo(code);
        if (outcome == null) {
            assertThat(body.has("outcome")).as("reads carry no outcome").isFalse();
        } else {
            assertThat(body.get("outcome").asString()).isEqualTo(outcome);
        }
        assertThat(body.get("type").asString()).isEqualTo("about:blank");
        assertThat(body.has("title")).isTrue();
    }

    private String open(boolean allowOverdraft) {
        String id = (allowOverdraft ? "funding-" : "acct-") + UUID.randomUUID();
        HttpResponse<String> response = api.put("/v1/accounts/" + id,
                "{\"currency\":\"USD\",\"allowOverdraft\":" + allowOverdraft + "}");
        assertThat(response.statusCode()).isEqualTo(201);
        return id;
    }

    private long balance(String accountId) {
        return json.readTree(api.get("/v1/accounts/" + accountId).body()).get("balance").asLong();
    }

    static String key() {
        return "k-" + UUID.randomUUID();
    }

    static String transfer(String debit, String credit, long amount) {
        return """
                {"debitAccountId":"%s","creditAccountId":"%s","amount":%d,"currency":"USD"}"""
                .formatted(debit, credit, amount);
    }

    static String transfer(String debit, String credit, long amount, String reference) {
        return """
                {"debitAccountId":"%s","creditAccountId":"%s","amount":%d,"currency":"USD","reference":"%s"}"""
                .formatted(debit, credit, amount, reference);
    }

    private static Map<String, String> headers(String... pairs) {
        Map<String, String> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
