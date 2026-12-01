package ledgerline.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import ledgerline.checker.CheckReport;
import ledgerline.checker.CheckResult;
import ledgerline.checker.Checker;
import ledgerline.checker.Invariants;
import ledgerline.checker.Status;
import ledgerline.checker.Violation;
import ledgerline.it.support.AcceptanceDatabase;
import ledgerline.it.support.AcceptanceTest;
import ledgerline.workload.TransferSpec;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * With the idempotency check switched off, a retried request posts a second transfer, and the
 * checker must see it. The proof that the checker can fail on the defect it exists to catch.
 */
@ActiveProfiles({"api", "mutation"})
@TestPropertySource(properties = "ledgerline.mutation.skip-idempotency=true")
class SkipIdempotencyMutationIT extends AcceptanceTest {

    private static final int RETRIES = 20;

    @Test
    void duplicateTransfersForOneKeyFailI3ThroughTheDuplicateCheck() throws Exception {
        Workload workload = Workload.generate(new WorkloadConfig(1, "setup", 2, 0, 1_000_000, 1, "USD"));
        WorkloadRunner.setup(client, workload);
        TransferSpec spec = new TransferSpec("retried-key", "acct-000001", "acct-000002", 250, "USD", null);

        List<Future<?>> sends = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int process = 1; process <= RETRIES; process++) {
                int id = process;
                sends.add(pool.submit(() -> client.transfer(id, spec)));
            }
        }
        for (Future<?> send : sends) {
            send.get();
        }

        assertThat(AcceptanceDatabase.transfersWithKey("retried-key")).isGreaterThan(1);
        CheckReport report = Checker.run(checkContext(history.toHistory()), Invariants.STAGE1);
        CheckResult i3 = report.result("I3-idempotency");
        assertThat(report.passed()).isFalse();
        assertThat(i3.status()).isEqualTo(Status.FAIL);
        assertThat(i3.hasViolation("I3.duplicate-transfers")).as(report.toJson()).isTrue();
        assertThat(i3.examples()).contains(new Violation("I3.duplicate-transfers", "retried-key"));
    }
}
