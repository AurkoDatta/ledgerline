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
import java.util.concurrent.CountDownLatch;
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
    private final Map<String, AtomicInteger> openPerKey = new ConcurrentHashMap<>();
    private final Map<String, Integer> maxOpenPerKey = new ConcurrentHashMap<>();
    private final Map<String, Integer> requestsPerKey = new ConcurrentHashMap<>();
    private final AtomicInteger completed = new AtomicInteger();
    private volatile long lastArrivalNanos;
    private volatile CountDownLatch gate;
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
            lastArrivalNanos = System.nanoTime();
            if (key != null) {
                int open = openPerKey.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
                maxOpenPerKey.merge(key, open, Math::max);
                requestsPerKey.merge(key, 1, Integer::sum);
            }
            try {
                CountDownLatch held = gate;
                if (held != null) {
                    held.await();
                }
                Thread.sleep(10);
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
            if (key != null) {
                openPerKey.get(key).decrementAndGet();
            }
            inFlight.decrementAndGet();
            completed.incrementAndGet();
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

    private static Workload withDuplicates(int transfers, double fraction) {
        return Workload.generate(new WorkloadConfig(5, "d1", 10, transfers, 1_000, 100, "USD", fraction));
    }

    @Test
    void aDoubledKeyIsSentTwiceAtOnceWithTheSameBodyAndEveryOtherKeyOnce() {
        Workload w = withDuplicates(100, 0.1);

        Map<Outcome, Long> outcomes = WorkloadRunner.runTransfers(client, w, 8);

        assertThat(outcomes).containsEntry(Outcome.APPLIED, 110L);
        assertThat(w.duplicateKeys()).hasSize(10);
        for (TransferSpec spec : w.transfers()) {
            boolean doubled = w.duplicateKeys().contains(spec.key());
            assertThat(requestsPerKey.get(spec.key())).as(spec.key()).isEqualTo(doubled ? 2 : 1);
            assertThat(maxOpenPerKey.get(spec.key())).as(spec.key() + " overlap").isEqualTo(doubled ? 2 : 1);
        }
        // the two sends of a key are two processes, each with its own open operation in the history
        long invokes = history.toHistory().attempts().size();
        assertThat(invokes).isEqualTo(110);
    }

    @Test
    void doubledSubmissionsNeedAtLeastTwoProcesses() {
        Workload w = withDuplicates(20, 0.5);

        assertThatThrownBy(() -> WorkloadRunner.runTransfers(client, w, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(WorkloadRunner.runTransfers(client, w, 2)).containsEntry(Outcome.APPLIED, 30L);
    }

    @Test
    void runForStopsStartingOperationsAtTheDeadlineAndWaitsForTheOnesInFlight() {
        Workload w = withDuplicates(100_000, 0.01);
        long begin = System.nanoTime();

        Map<Outcome, Long> outcomes = WorkloadRunner.runFor(client, w, 8, Duration.ofMillis(400));

        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;
        long sent = outcomes.values().stream().mapToLong(Long::longValue).sum();
        assertThat(sent).isPositive().isLessThan(100_000);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(400);
        // nothing new reached the server after the deadline (a request begun just before it may land a moment later)
        assertThat((lastArrivalNanos - begin) / 1_000_000).isLessThan(400 + 600);
        // returned only after every request was answered: nothing is left open anywhere
        assertThat(completed.get()).isEqualTo((int) sent);
        assertThat(inFlight.get()).isZero();
        assertThat(client.inFlight()).isZero();
        assertThat(history.toHistory().attempts()).hasSize((int) sent);
    }

    @Test
    void runForTakesTransfersInWorkloadOrderSoAShorterRunIsAPrefix() {
        Workload w = withDuplicates(100_000, 0);

        WorkloadRunner.runFor(client, w, 8, Duration.ofMillis(300));

        int started = keys.size();
        assertThat(started).isPositive().isLessThan(100_000);
        Set<String> firstN = new java.util.HashSet<>();
        w.transfers().subList(0, started).forEach(t -> firstN.add(t.key()));
        assertThat(keys).isEqualTo(firstN);
    }

    @Test
    void runForEndsEarlyWhenTheWorkloadRunsOut() {
        Workload w = withDuplicates(40, 0);
        long begin = System.nanoTime();

        Map<Outcome, Long> outcomes = WorkloadRunner.runFor(client, w, 8, Duration.ofSeconds(30));

        assertThat(outcomes).containsEntry(Outcome.APPLIED, 40L);
        assertThat((System.nanoTime() - begin) / 1_000_000).isLessThan(10_000);
    }

    @Test
    void runForWithAZeroDurationStartsNothingAndRefusesANegativeOne() {
        assertThat(WorkloadRunner.runFor(client, withDuplicates(40, 0), 4, Duration.ZERO)).isEmpty();
        assertThatThrownBy(() -> WorkloadRunner.runFor(client, withDuplicates(40, 0), 4, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void inFlightCountsRequestsFromStartToCompletionAndIsZeroAfterwards() throws Exception {
        gate = new CountDownLatch(1);
        TransferSpec spec = new TransferSpec("gate-1", "acct-000001", "acct-000002", 5, "USD", null);
        assertThat(client.inFlight()).isZero();

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> client.transfer(1, spec));
            var second = pool.submit(() -> client.transfer(2, new TransferSpec("gate-2", "acct-000001",
                    "acct-000002", 6, "USD", null)));
            long limit = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (client.inFlight() < 2 && System.nanoTime() < limit) {
                Thread.sleep(5);
            }
            assertThat(client.inFlight()).isEqualTo(2);
            gate.countDown();
            first.get();
            second.get();
        }

        assertThat(client.inFlight()).isZero();
    }

    @Test
    void aRetriedRequestCountsOnceUntilItsLastAttemptEnds() {
        transferStatus = 503;
        TransferSpec spec = new TransferSpec("retry-1", "acct-000001", "acct-000002", 5, "USD", null);

        var result = client.transfer(1, spec);

        assertThat(result.attempts()).isEqualTo(2);
        assertThat(client.inFlight()).isZero();
    }
}
