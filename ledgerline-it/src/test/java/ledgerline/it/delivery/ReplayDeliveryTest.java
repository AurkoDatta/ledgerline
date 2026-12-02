package ledgerline.it.delivery;

import java.time.Duration;
import java.util.Map;

import ledgerline.client.Outcome;
import ledgerline.workload.Workload;

/**
 * Shared steps for scenarios (d) and (e): run a workload and drain, stop the consumer, reset its
 * group to the earliest offsets, start a consumer again and drain. Every event comes back once more.
 */
abstract class ReplayDeliveryTest extends DeliveryTestBase {

    static final int TRANSFERS = 300;

    /** Runs the replay. {@code mutantEnv} null restarts the same consumer; otherwise a new one with that env. */
    static Map<Outcome, Long> runThenReplay(long seed, String prefix, Map<String, String> mutantEnv) throws Exception {
        Workload workload = workload(seed, prefix, TRANSFERS);
        Map<Outcome, Long> outcomes = startWorkload(workload, 16).get();
        topology.drain();

        topology.stopApp("consumer");
        resetWhenTheGroupIsEmpty();
        if (topology.consumerLag() == 0) {
            throw new AssertionError("the reset left no lag, so nothing would be replayed");
        }
        if (mutantEnv == null) {
            topology.startStoppedApp("consumer");
        } else {
            topology.startApp("mutant", "consumer", mutantEnv);
        }
        topology.drain();
        return outcomes;
    }

    /** The reset is refused while the stopped member's session is still open, so retry briefly. */
    private static void resetWhenTheGroupIsEmpty() {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            try {
                topology.resetGroupToEarliest();
                return;
            } catch (IllegalStateException e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
                DeliveryTopology.sleep(Duration.ofMillis(500));
            }
        }
    }
}
