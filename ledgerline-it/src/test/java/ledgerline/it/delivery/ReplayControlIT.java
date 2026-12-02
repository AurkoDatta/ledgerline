package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import ledgerline.checker.CheckReport;
import ledgerline.client.Outcome;
import org.junit.jupiter.api.Test;

/** Scenario (e), the control for (d): the same full replay into the normal consumer changes nothing. */
class ReplayControlIT extends ReplayDeliveryTest {

    @Test
    void replayIntoTheNormalConsumerIsANoOp() throws Exception {
        Map<Outcome, Long> outcomes = runThenReplay(20261204L, "control", null);

        assertAllAnswered(outcomes, TRANSFERS);
        assertThat(topology.count("SELECT count(*) FROM downstream.account_activity"))
                .isEqualTo(2 * topology.published());
        CheckReport report = check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }
}
