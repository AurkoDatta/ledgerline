package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import ledgerline.checker.CheckReport;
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
        KilledRun run = postAndKillAtThreePoints("consumer", workload, 4, topology::inboxRows,
                () -> topology.published() - topology.inboxRows());
        topology.drain();

        assertThat(run.progress()).hasSize(3).doesNotHaveDuplicates().isSorted();
        assertThat(run.backlogs()).hasSize(3).allSatisfy(b -> assertThat(b).isPositive());
        assertAllAnswered(run.outcomes(), TRANSFERS);
        assertThat(topology.inboxRows()).isEqualTo(topology.published());
        CheckReport report = check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }
}
