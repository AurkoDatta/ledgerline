package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import ledgerline.checker.CheckReport;
import ledgerline.client.Outcome;
import ledgerline.workload.Workload;
import org.junit.jupiter.api.Test;

/**
 * Scenario (c): the consumer is killed with SIGKILL three times while published events are still
 * unconsumed, so some batches die between the database commit and the offset commit and come back.
 */
class ConsumerKillDeliveryIT extends DeliveryTestBase {

    private static final int TRANSFERS = 2_000;

    @Test
    void consumerKilledEarlyMiddleAndLateAppliesEveryEventExactlyOnce() throws Exception {
        Workload workload = workload(20261203L, "consumerkill", TRANSFERS);
        CompletableFuture<Map<Outcome, Long>> running = startWorkload(workload, 4);

        List<Long> backlogs = killAtThreePoints("consumer", topology::inboxRows,
                () -> topology.published() - topology.inboxRows(), (long) (TRANSFERS * 0.9));
        Map<Outcome, Long> outcomes = running.get();
        topology.drain();

        assertThat(backlogs).hasSize(3).allSatisfy(b -> assertThat(b).isPositive());
        assertAllAnswered(outcomes, TRANSFERS);
        assertThat(topology.inboxRows()).isEqualTo(topology.published());
        CheckReport report = check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }
}
