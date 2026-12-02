package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import ledgerline.checker.CheckReport;
import ledgerline.checker.Status;
import ledgerline.client.Outcome;
import ledgerline.workload.Workload;
import org.junit.jupiter.api.Test;

/** Scenario (a): no faults. Every posted transfer reaches the downstream side exactly once. */
class NoFaultDeliveryIT extends DeliveryTestBase {

    private static final int TRANSFERS = 2_000;

    @Test
    void twoThousandTransfersDrainAndEveryInvariantHolds() throws Exception {
        Workload workload = workload(20261201L, "nofault", TRANSFERS);

        Map<Outcome, Long> outcomes = startWorkload(workload, 32).get();
        topology.drain();

        assertAllAnswered(outcomes, TRANSFERS);
        assertThat(topology.inboxRows()).isEqualTo(topology.published());
        CheckReport report = check();
        assertThat(report.result("I6-effectively-once").status()).isEqualTo(Status.PASS);
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }
}
