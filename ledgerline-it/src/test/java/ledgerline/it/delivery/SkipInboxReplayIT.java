package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import ledgerline.checker.CheckReport;
import ledgerline.checker.CheckResult;
import ledgerline.checker.Status;
import ledgerline.client.Outcome;
import org.junit.jupiter.api.Test;

/**
 * Scenario (d), the mutation proof: replaying the topic into a consumer that skips the inbox applies
 * every effect a second time, and I6 must report it through {@code I6.effect-duplicate}.
 */
class SkipInboxReplayIT extends ReplayDeliveryTest {

    @Test
    void replayWithSkipInboxIsCaughtAsDuplicateEffects() throws Exception {
        Map<Outcome, Long> outcomes = runThenReplay(20261204L, "skipinbox", Map.of(
                "SPRING_PROFILES_ACTIVE", "consumer,mutation",
                "LEDGERLINE_MUTATION_SKIP_INBOX", "true"));

        assertAllAnswered(outcomes, TRANSFERS);
        CheckReport report = check();
        CheckResult i6 = report.result("I6-effectively-once");
        assertThat(i6.status()).as(report.toJson()).isEqualTo(Status.FAIL);
        assertThat(i6.hasViolation("I6.effect-duplicate")).as(report.toJson()).isTrue();
        assertThat(topology.count("SELECT count(*) FROM downstream.account_activity"))
                .isEqualTo(4 * topology.published());
    }
}
