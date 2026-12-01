package ledgerline.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import ledgerline.checker.CheckReport;
import ledgerline.checker.Checker;
import ledgerline.checker.Invariants;
import ledgerline.client.Outcome;
import ledgerline.it.support.AcceptanceTest;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;
import org.junit.jupiter.api.Test;

class TenThousandTransfersIT extends AcceptanceTest {

    private static final int ACCOUNTS = 100;
    private static final int TRANSFERS = 10_000;
    private static final int IN_FLIGHT = 64;

    @Test
    void tenThousandTransfersAcrossOneHundredAccountsKeepEveryInvariant() {
        Workload workload = Workload.generate(
                new WorkloadConfig(20261130L, "load", ACCOUNTS, TRANSFERS, 1_000_000, 100_000, "USD"));
        WorkloadRunner.setup(client, workload);

        Map<Outcome, Long> outcomes = WorkloadRunner.runTransfers(client, workload, IN_FLIGHT);

        long answered = outcomes.getOrDefault(Outcome.APPLIED, 0L) + outcomes.getOrDefault(Outcome.REJECTED, 0L);
        assertThat(answered).as("outcomes %s", outcomes).isEqualTo(TRANSFERS);
        assertThat(outcomes.getOrDefault(Outcome.APPLIED, 0L)).isGreaterThan(TRANSFERS / 2);

        CheckReport report = Checker.run(checkContext(history.toHistory()), Invariants.STAGE1);
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }
}
