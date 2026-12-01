package ledgerline.workload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import ledgerline.client.ClientSettings;
import ledgerline.client.LedgerClient;
import ledgerline.client.Outcome;
import ledgerline.history.HistoryRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WorkloadRunnerTest {

    private static final ClientSettings FAST =
            new ClientSettings(Duration.ofSeconds(2), 2, Duration.ofSeconds(5), Duration.ofMillis(1), Duration.ofMillis(2));

    private HttpServer server;
    private final Set<String> keys = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private volatile int transferStatus = 201;
    private HistoryRecorder history;
    private LedgerClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            boolean account = exchange.getRequestURI().getPath().startsWith("/v1/accounts");
            if (key != null) {
                keys.add(key);
            }
            int status = account ? 201 : key.contains("mint") ? 201 : transferStatus;
            byte[] body = "{\"transferId\":\"0193a7a0-0000-7000-8000-000000000001\",\"code\":\"INSUFFICIENT_FUNDS\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
            inFlight.decrementAndGet();
        });
        server.start();
        history = new HistoryRecorder();
        client = new LedgerClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "k", history, System.nanoTime(), FAST);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static Workload workload() {
        return Workload.generate(new WorkloadConfig(5, "r1", 10, 200, 1_000, 100, "USD"));
    }

    @Test
    void setupCreatesEveryAccountAndMintsEachOne() {
        Workload w = workload();
        WorkloadRunner.setup(client, w);
        assertThat(keys).hasSize(10);
        assertThat(history.toHistory().attempts()).hasSize(11 + 10);
    }

    @Test
    void setupFailsLoudlyWhenAnOperationIsNotApplied() {
        transferStatus = 201;
        Workload w = workload();
        server.removeContext("/");
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        assertThatThrownBy(() -> WorkloadRunner.setup(client, w)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void runsEveryTransferWithinTheConcurrencyLimitAndCountsOutcomes() {
        Workload w = workload();
        Map<Outcome, Long> outcomes = WorkloadRunner.runTransfers(client, w, 8);
        assertThat(outcomes).containsEntry(Outcome.APPLIED, 200L);
        assertThat(keys).hasSize(200);
        assertThat(maxInFlight.get()).isLessThanOrEqualTo(8);
        assertThat(history.toHistory().attempts()).hasSize(200);
    }

    @Test
    void countsRejections() {
        transferStatus = 422;
        Map<Outcome, Long> outcomes = WorkloadRunner.runTransfers(client, workload(), 4);
        assertThat(outcomes).containsEntry(Outcome.REJECTED, 200L);
    }
}
