package ledgerline.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import ledgerline.history.Attempt;
import ledgerline.history.EventType;
import ledgerline.history.HistoryRecorder;
import ledgerline.workload.AccountSpec;
import ledgerline.workload.TransferSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LedgerClientTest {

    private static final ClientSettings FAST =
            new ClientSettings(Duration.ofMillis(300), 5, Duration.ofSeconds(30), Duration.ofMillis(1), Duration.ofMillis(5));
    private static final String TID = "0193a7a0-0000-7000-8000-000000000001";
    private static final TransferSpec SPEC = new TransferSpec("k-1", "acct-1", "acct-2", 700, "USD", "inv-1");

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private volatile Function<Integer, Reply> script = n -> reply(201, "{}");
    private HistoryRecorder history;
    private LedgerClient client;

    record Seen(String method, String path, String apiKey, String idempotencyKey, String body) {}

    record Reply(int status, String body, long delayMs, boolean drop, String retryAfter) {
        Reply(int status, String body, long delayMs, boolean drop) {
            this(status, body, delayMs, drop, null);
        }
    }

    static Reply reply(int status, String body) {
        return new Reply(status, body, 0, false);
    }

    static String created() {
        return "{\"transferId\":\"" + TID + "\",\"status\":\"posted\"}";
    }

    static String problem(String code, String outcome) {
        return "{\"code\":\"" + code + "\"" + (outcome == null ? "" : ",\"outcome\":\"" + outcome + "\"") + "}";
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("X-Api-Key"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"), body));
            Reply reply = script.apply(seen.size());
            if (reply.delayMs() > 0) {
                try {
                    Thread.sleep(reply.delayMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (reply.drop()) {
                exchange.close();
                return;
            }
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (reply.retryAfter() != null) {
                exchange.getResponseHeaders().add("Retry-After", reply.retryAfter());
            }
            if (exchange.getRequestURI().getPath().equals("/v1/transfers") && reply.status() == 201 && seen.size() > 1) {
                exchange.getResponseHeaders().add("Idempotent-Replayed", "true");
            }
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        history = new HistoryRecorder();
        client = new LedgerClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "test-key", history, System.nanoTime(), FAST);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private List<Attempt> attempts() {
        return history.toHistory().attempts();
    }

    @Test
    void sendsTheContractedRequest() {
        script = n -> reply(201, created());
        client.transfer(1, SPEC);
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/transfers");
        assertThat(request.apiKey()).isEqualTo("test-key");
        assertThat(request.idempotencyKey()).isEqualTo("k-1");
        assertThat(request.body()).contains("\"debitAccountId\":\"acct-1\"", "\"creditAccountId\":\"acct-2\"",
                "\"amount\":700", "\"currency\":\"USD\"", "\"reference\":\"inv-1\"");
    }

    @Test
    void createdTransferIsApplied() {
        script = n -> reply(201, created());
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(result.transferId()).isEqualTo(TID);
        assertThat(result.attempts()).isEqualTo(1);
        Attempt attempt = attempts().get(0);
        assertThat(attempt.invoke().f()).isEqualTo("transfer");
        assertThat(attempt.invoke().value().get("amount").asLong()).isEqualTo(700);
        assertThat(attempt.completion().type()).isEqualTo(EventType.OK);
        assertThat(attempt.completion().value().get("transferId").asString()).isEqualTo(TID);
        assertThat(attempt.completion().value().get("replayed").asBoolean()).isFalse();
        assertThat(attempt.completion().http()).isEqualTo(201);
    }

    @Test
    void replayHeaderIsRecorded() {
        script = n -> reply(201, created());
        client.transfer(1, SPEC);
        client.transfer(1, SPEC);
        assertThat(attempts().get(1).completion().value().get("replayed").asBoolean()).isTrue();
    }

    @Test
    void mintsAreRecordedUnderTheirOwnOperationName() {
        script = n -> reply(201, created());
        client.mint(1, SPEC);
        assertThat(attempts().get(0).f()).isEqualTo("mint");
    }

    @Test
    void businessRejectionIsFinalAndRecordedAsFail() {
        script = n -> reply(422, problem("INSUFFICIENT_FUNDS", null));
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(seen).hasSize(1);
        assertThat(attempts().get(0).completion().type()).isEqualTo(EventType.FAIL);
        assertThat(attempts().get(0).completion().code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(attempts().get(0).completion().http()).isEqualTo(422);
    }

    @Test
    void otherClientErrorsAreFailAndNotRetried() {
        for (int status : new int[] {400, 401, 409}) {
            seen.clear();
            script = n -> reply(status, problem("X", null));
            RequestResult result = client.transfer(1, SPEC);
            assertThat(result.outcome()).as("status %d", status).isEqualTo(Outcome.FAILED);
            assertThat(seen).as("status %d", status).hasSize(1);
        }
    }

    @Test
    void notAppliedUnavailableIsFailAndIsRetriedUntilItSucceeds() {
        script = n -> n < 3 ? reply(503, problem("UNAVAILABLE", "not_applied")) : reply(201, created());
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(result.attempts()).isEqualTo(3);
        assertThat(attempts()).extracting(Attempt::outcome)
                .containsExactly(EventType.FAIL, EventType.FAIL, EventType.OK);
    }

    @Test
    void unknownOutcomeStatusesAreInfoAndRetried() {
        for (Reply unknown : List.of(reply(503, problem("KEY_IN_FLIGHT", "unknown")),
                reply(500, problem("INTERNAL", "unknown")), reply(503, "not json"))) {
            seen.clear();
            script = n -> n == 1 ? unknown : reply(201, created());
            RequestResult result = client.transfer(1, SPEC);
            assertThat(result.outcome()).isEqualTo(Outcome.APPLIED);
            assertThat(result.attempts()).isEqualTo(2);
        }
        assertThat(attempts()).extracting(Attempt::outcome).contains(EventType.INFO);
    }

    @Test
    void timeoutIsInfoAndDroppedConnectionIsInfo() {
        script = n -> n == 1 ? new Reply(201, created(), 1_000, false)
                : n == 2 ? new Reply(0, "", 0, true) : reply(201, created());
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(result.attempts()).isEqualTo(3);
        List<Attempt> recorded = attempts();
        assertThat(recorded.get(0).completion().type()).isEqualTo(EventType.INFO);
        assertThat(recorded.get(0).completion().code()).isEqualTo("TIMEOUT");
        assertThat(recorded.get(1).completion().type()).isEqualTo(EventType.INFO);
        assertThat(recorded.get(1).completion().http()).isNull();
    }

    @Test
    void giveUpAfterFiveAttemptsLeavesItIndefinite() {
        script = n -> reply(500, problem("INTERNAL", "unknown"));
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.INDEFINITE);
        assertThat(result.attempts()).isEqualTo(5);
        assertThat(seen).hasSize(5);
    }

    @Test
    void exhaustedNotAppliedRetriesAreAFailedRequest() {
        script = n -> reply(503, problem("UNAVAILABLE", "not_applied"));
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.attempts()).isEqualTo(5);
    }

    @Test
    void definiteFailureAfterAnIndefiniteAttemptStaysIndefinite() {
        script = n -> n == 1 ? reply(500, problem("INTERNAL", "unknown")) : reply(409, problem("IDEMPOTENCY_KEY_REUSED", null));
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.INDEFINITE);
        assertThat(result.attempts()).isEqualTo(2);
    }

    @Test
    void retryWindowStopsRetriesEarly() {
        ClientSettings tight = new ClientSettings(
                Duration.ofMillis(300), 5, Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(100));
        client = new LedgerClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "test-key", history, System.nanoTime(), tight);
        script = n -> reply(500, problem("INTERNAL", "unknown"));
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.outcome()).isEqualTo(Outcome.INDEFINITE);
        assertThat(result.attempts()).isEqualTo(1);
    }

    @Test
    void everyRetryIsItsOwnInvokeCompletePairWithTheSameKeyAndBody() {
        script = n -> n < 3 ? reply(500, problem("INTERNAL", "unknown")) : reply(201, created());
        client.transfer(7, SPEC);
        List<Attempt> recorded = attempts();
        assertThat(recorded).hasSize(3);
        assertThat(recorded).allSatisfy(a -> {
            assertThat(a.invoke().process()).isEqualTo(7);
            assertThat(a.key()).isEqualTo("k-1");
            assertThat(a.completion().process()).isEqualTo(7);
        });
        assertThat(seen).extracting(Seen::idempotencyKey).containsOnly("k-1");
        assertThat(new ArrayList<>(seen).stream().map(Seen::body).distinct()).hasSize(1);
        assertThat(recorded.get(2).invoke().t()).isGreaterThan(recorded.get(0).completion().t());
    }

    @Test
    void createAccountSendsPutAndTreatsBothCreatedAndExistingAsApplied() {
        script = n -> n == 1 ? reply(201, "{}") : reply(200, "{}");
        AccountSpec account = new AccountSpec("acct-1", "USD", false);
        assertThat(client.createAccount(1, account).outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(client.createAccount(1, account).outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(seen.get(0).method()).isEqualTo("PUT");
        assertThat(seen.get(0).path()).isEqualTo("/v1/accounts/acct-1");
        assertThat(seen.get(0).body()).contains("\"currency\":\"USD\"", "\"allowOverdraft\":false");
        assertThat(attempts().get(0).f()).isEqualTo("create_account");
        assertThat(attempts().get(0).key()).isEqualTo("acct-1");
    }

    @Test
    void anAttemptNeverRunsPastTheRetryWindow() {
        ClientSettings tight = new ClientSettings(
                Duration.ofSeconds(5), 5, Duration.ofMillis(400), Duration.ofMillis(1), Duration.ofMillis(1));
        client = new LedgerClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "test-key", history, System.nanoTime(), tight);
        script = n -> new Reply(201, created(), 3_000, false);
        long start = System.nanoTime();
        RequestResult result = client.transfer(1, SPEC);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        assertThat(result.outcome()).isEqualTo(Outcome.INDEFINITE);
    }

    @Test
    void retryAfterRaisesThePauseUpToTheMaximum() {
        ClientSettings settings = new ClientSettings(
                Duration.ofSeconds(2), 3, Duration.ofSeconds(10), Duration.ofMillis(1), Duration.ofMillis(200));
        client = new LedgerClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "test-key", history, System.nanoTime(), settings);
        script = n -> n == 1 ? new Reply(503, problem("UNAVAILABLE", "not_applied"), 0, false, "1") : reply(201, created());
        client.transfer(1, SPEC);
        List<Attempt> recorded = attempts();
        long gapMs = (recorded.get(1).invoke().t() - recorded.get(0).completion().t()) / 1_000_000;
        assertThat(gapMs).isBetween(190L, 600L);
    }

    @Test
    void noNewAttemptStartsWithUnderOneSecondLeftInTheWindow() {
        ClientSettings settings = new ClientSettings(
                Duration.ofSeconds(2), 5, Duration.ofMillis(1_500), Duration.ofMillis(1), Duration.ofMillis(1));
        client = new LedgerClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "test-key", history, System.nanoTime(), settings);
        script = n -> new Reply(500, problem("INTERNAL", "unknown"), 700, false);
        RequestResult result = client.transfer(1, SPEC);
        assertThat(result.attempts()).isEqualTo(1);
        assertThat(result.outcome()).isEqualTo(Outcome.INDEFINITE);
        assertThat(seen).hasSize(1);
    }
}
