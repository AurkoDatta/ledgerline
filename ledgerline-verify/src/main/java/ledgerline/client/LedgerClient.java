package ledgerline.client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import ledgerline.history.EventType;
import ledgerline.history.HistoryEvent;
import ledgerline.history.HistorySink;
import ledgerline.workload.AccountSpec;
import ledgerline.workload.TransferSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * HTTP client for the ledger API that records every attempt in a history and follows the client
 * retry rules: an attempt that ends indefinitely, or with a 503 that was not applied, is retried
 * with the same key and body. Each attempt is its own invoke and completion. A caller uses one process id
 * per concurrent operation.
 */
public final class LedgerClient {

    private static final Duration MIN_ATTEMPT_TIME = Duration.ofSeconds(1);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final URI base;
    private final String apiKey;
    private final HistorySink history;
    private final long runStartNanos;
    private final ClientSettings settings;
    private final HttpClient http;
    private final AtomicInteger inFlight = new AtomicInteger();

    public LedgerClient(URI base, String apiKey, HistorySink history, long runStartNanos, ClientSettings settings) {
        this.base = base;
        this.apiKey = apiKey;
        this.history = history;
        this.runStartNanos = runStartNanos;
        this.settings = settings;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(settings.requestTimeout())
                .build();
    }

    public RequestResult transfer(int process, TransferSpec spec) {
        return post(process, "transfer", spec);
    }

    /** A mint is an ordinary transfer from the funding account, recorded under its own name. */
    public RequestResult mint(int process, TransferSpec spec) {
        return post(process, "mint", spec);
    }

    public RequestResult createAccount(int process, AccountSpec spec) {
        ObjectNode value = MAPPER.createObjectNode()
                .put("id", spec.id()).put("currency", spec.currency()).put("allowOverdraft", spec.allowOverdraft());
        ObjectNode body = MAPPER.createObjectNode()
                .put("currency", spec.currency()).put("allowOverdraft", spec.allowOverdraft());
        HttpRequest.Builder request = request("/v1/accounts/" + spec.id()).PUT(json(body));
        return run(process, "create_account", spec.id(), value, request);
    }

    private RequestResult post(int process, String f, TransferSpec spec) {
        ObjectNode value = MAPPER.createObjectNode()
                .put("debit", spec.debit()).put("credit", spec.credit())
                .put("amount", spec.amount()).put("currency", spec.currency());
        ObjectNode body = MAPPER.createObjectNode()
                .put("debitAccountId", spec.debit()).put("creditAccountId", spec.credit())
                .put("amount", spec.amount()).put("currency", spec.currency());
        if (spec.reference() != null) {
            value.put("reference", spec.reference());
            body.put("reference", spec.reference());
        }
        HttpRequest.Builder request = request("/v1/transfers")
                .header("Idempotency-Key", spec.key())
                .POST(json(body));
        return run(process, f, spec.key(), value, request);
    }

    /** Requests started and not yet completed, with every retry of a request counted inside that request. */
    public int inFlight() {
        return inFlight.get();
    }

    private RequestResult run(int process, String f, String key, JsonNode invokeValue, HttpRequest.Builder request) {
        inFlight.incrementAndGet();
        try {
            return attempts(process, f, key, invokeValue, request);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private RequestResult attempts(
            int process, String f, String key, JsonNode invokeValue, HttpRequest.Builder request) {
        long started = System.nanoTime();
        boolean sawIndefinite = false;
        Attempt last = null;
        for (int attempt = 1; attempt <= settings.maxAttempts(); attempt++) {
            Duration remaining = settings.retryWindow().minus(Duration.ofNanos(System.nanoTime() - started));
            if (attempt > 1 && remaining.compareTo(minAttemptTime()) < 0) {
                // Too little time for a real answer: a short timeout would only record a false indefinite.
                return result(sawIndefinite ? Outcome.INDEFINITE : Outcome.FAILED, attempt - 1, last);
            }
            Duration timeout = remaining.compareTo(settings.requestTimeout()) < 0 ? remaining : settings.requestTimeout();
            history.append(HistoryEvent.invoke(now(), process, f, key, invokeValue));
            last = send(HttpRequest.newBuilder(request.build(), (name, value) -> true).timeout(timeout).build());
            history.append(HistoryEvent.complete(
                    now(), process, last.type(), f, key, last.historyValue(), last.code(), last.http()));
            if (last.type() == EventType.OK) {
                return result(Outcome.APPLIED, attempt, last);
            }
            if (last.type() == EventType.FAIL && Integer.valueOf(422).equals(last.http())) {
                return result(Outcome.REJECTED, attempt, last);
            }
            sawIndefinite |= last.type() == EventType.INFO;
            if (last.type() == EventType.FAIL && !retriableFailure(last)) {
                return result(sawIndefinite ? Outcome.INDEFINITE : Outcome.FAILED, attempt, last);
            }
            Duration pause = settings.pause(attempt, last.retryAfter());
            boolean outOfTime = Duration.ofNanos(System.nanoTime() - started).plus(pause)
                    .compareTo(settings.retryWindow()) > 0;
            if (attempt == settings.maxAttempts() || outOfTime || !sleep(pause)) {
                return result(sawIndefinite ? Outcome.INDEFINITE : Outcome.FAILED, attempt, last);
            }
        }
        throw new IllegalStateException("unreachable: maxAttempts is at least 1");
    }

    private Duration minAttemptTime() {
        return settings.requestTimeout().compareTo(MIN_ATTEMPT_TIME) < 0 ? settings.requestTimeout() : MIN_ATTEMPT_TIME;
    }

    private static boolean retriableFailure(Attempt attempt) {
        return Integer.valueOf(503).equals(attempt.http());
    }

    private static RequestResult result(Outcome outcome, int attempts, Attempt last) {
        return new RequestResult(outcome, attempts, last.http(), last.code(), last.body());
    }

    private Attempt send(HttpRequest request) {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return Attempt.fromResponse(response.statusCode(), response.body(),
                    response.headers().firstValue("Idempotent-Replayed").map(Boolean::parseBoolean).orElse(false),
                    response.headers().firstValue("Retry-After").map(LedgerClient::seconds).orElse(null));
        } catch (HttpTimeoutException e) {
            return Attempt.indefinite("TIMEOUT", null);
        } catch (IOException e) {
            return Attempt.indefinite("IO_ERROR", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Attempt.indefinite("INTERRUPTED", null);
        }
    }

    private static Duration seconds(String value) {
        try {
            return Duration.ofSeconds(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean sleep(Duration pause) {
        try {
            Thread.sleep(pause);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(base.resolve(path))
                .timeout(settings.requestTimeout())
                .header("X-Api-Key", apiKey)
                .header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher json(JsonNode node) {
        return HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(node), StandardCharsets.UTF_8);
    }

    private long now() {
        return System.nanoTime() - runStartNanos;
    }
}
