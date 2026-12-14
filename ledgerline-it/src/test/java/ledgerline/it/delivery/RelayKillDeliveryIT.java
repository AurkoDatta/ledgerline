package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import ledgerline.checker.CheckReport;
import ledgerline.workload.Workload;
import org.junit.jupiter.api.Test;

/** Scenario (b): the relay is killed with SIGKILL three times while events are unpublished. */
class RelayKillDeliveryIT extends DeliveryTestBase {

    private static final int TRANSFERS = 2_000;

    @Test
    void relayKilledEarlyMiddleAndLateLosesNothingAndDuplicatesNothingDownstream() throws Exception {
        Workload workload = workload(20261202L, "relaykill", TRANSFERS);
        KilledRun run = postAndKillAtThreePoints("relay", workload, 4, topology::published, topology::unpublished,
                topology::killAndRestart);
        topology.drain();

        assertThat(run.progress()).hasSize(3).doesNotHaveDuplicates().isSorted();
        assertThat(run.backlogs()).hasSize(3).allSatisfy(b -> assertThat(b).isPositive());
        assertAllAnswered(run.outcomes(), TRANSFERS);
        assertThat(topology.inboxRows()).isEqualTo(topology.published());
        CheckReport report = check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }
}
