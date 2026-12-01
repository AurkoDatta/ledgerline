package ledgerline.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import ledgerline.checker.CheckReport;
import ledgerline.checker.Checker;
import ledgerline.checker.Invariants;
import ledgerline.client.Outcome;
import ledgerline.client.RequestResult;
import ledgerline.it.support.AcceptanceDatabase;
import ledgerline.it.support.AcceptanceTest;
import ledgerline.workload.TransferSpec;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;
import org.junit.jupiter.api.Test;

class IdempotencyAcceptanceIT extends AcceptanceTest {

    private static final int REQUESTS = 100;

    @Test
    void oneHundredConcurrentRequestsWithOneKeyCreateOneTransfer() throws Exception {
        setUpAccounts();
        TransferSpec spec = new TransferSpec("same-key", "acct-000001", "acct-000002", 250, "USD", "inv-1");

        List<RequestResult> results = sendConcurrently(spec);

        assertThat(results).hasSize(REQUESTS);
        assertThat(results).allSatisfy(r -> assertThat(r.outcome()).isEqualTo(Outcome.APPLIED));
        assertThat(results).allSatisfy(r -> assertThat(r.httpStatus()).isEqualTo(201));
        assertThat(results.stream().map(RequestResult::body).distinct()).hasSize(1);
        assertThat(results.stream().map(RequestResult::transferId).distinct()).hasSize(1);
        assertThat(AcceptanceDatabase.transfersWithKey("same-key")).isEqualTo(1);

        CheckReport report = Checker.run(checkContext(history.toHistory()), Invariants.STAGE1);
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }

    @Test
    void theSameKeyWithAnotherBodyGetsA409AndChangesNothing() {
        setUpAccounts();
        TransferSpec original = new TransferSpec("reused-key", "acct-000001", "acct-000002", 250, "USD", null);
        TransferSpec different = new TransferSpec("reused-key", "acct-000001", "acct-000002", 251, "USD", null);

        RequestResult first = client.transfer(1, original);
        RequestResult second = client.transfer(1, different);

        assertThat(first.outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(second.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(second.httpStatus()).isEqualTo(409);
        assertThat(second.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(AcceptanceDatabase.transfersWithKey("reused-key")).isEqualTo(1);
    }

    /** Creates the funding account and acct-000001 and acct-000002, each holding 1,000,000. */
    private void setUpAccounts() {
        WorkloadRunner.setup(client, Workload.generate(new WorkloadConfig(1, "setup", 2, 0, 1_000_000, 1, "USD")));
    }

    private List<RequestResult> sendConcurrently(TransferSpec spec) throws InterruptedException, ExecutionException {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RequestResult>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int process = 1; process <= REQUESTS; process++) {
                int id = process;
                futures.add(pool.submit(() -> {
                    start.await();
                    return client.transfer(id, spec);
                }));
            }
            start.countDown();
        }
        List<RequestResult> results = new ArrayList<>();
        for (Future<RequestResult> future : futures) {
            results.add(future.get());
        }
        return results;
    }
}
