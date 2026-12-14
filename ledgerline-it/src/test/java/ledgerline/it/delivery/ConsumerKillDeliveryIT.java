package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import ledgerline.checker.CheckReport;
import ledgerline.workload.Workload;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scenario (c): the consumer is killed with SIGKILL three times while published events are still
 * unconsumed, each time after the database commit of a batch and before its offset commit, so that
 * batch comes back and the inbox has to turn it into a no-op.
 *
 * <p>The two commits are one broker round trip apart, too close to hit from outside. So for each kill
 * the consumer is first cut off from Kafka (taken off the Kafka network; it keeps Postgres): thawed, it
 * applies the records it has already fetched, commits them to the database and then sends an offset
 * commit that never arrives. It gets the SIGKILL there and reaches Kafka again only once the container
 * has exited. Freezing the broker instead would not do: the commit waits in its socket buffer and
 * lands when it thaws.
 *
 * <p>What this proves about the commit order: cut off from Kafka, only a consumer that commits to the
 * database before it commits offsets can apply anything new, and no committed offset may cover a row
 * it applied then, which the test checks after each kill. A consumer that commits offsets first either
 * blocks on that commit and applies nothing, so the kill fails, or applies a batch whose offsets it
 * had committed already, which that check or the check that committed offsets never run ahead of the
 * database rows catches. After the drain, every event is applied exactly once and the restarted
 * consumer skipped exactly the rows that came back as duplicates.
 */
class ConsumerKillDeliveryIT extends DeliveryTestBase {

    private static final Logger log = LoggerFactory.getLogger(ConsumerKillDeliveryIT.class);
    private static final int TRANSFERS = 2_000;
    private static final String DUPLICATES = "ledgerline_consumer_duplicates_skipped_total";
    private static final Duration WINDOW_WAIT = Duration.ofSeconds(5);
    private static final Duration RECOVERY_WAIT = Duration.ofSeconds(30);
    private static final int CUT_ATTEMPTS = 3;

    /** Per kill: database rows applied with the broker cut off, none of them with a committed offset. */
    private final List<Long> uncommitted = new ArrayList<>();

    /** Applied rows without a committed offset after the last kill: what the restarted consumer gets again. */
    private long lastGap;

    @Test
    void consumerKilledEarlyMiddleAndLateAppliesEveryEventExactlyOnce() throws Exception {
        Workload workload = workload(20261203L, "consumerkill", TRANSFERS);
        KilledRun run = postAndKillAtThreePoints("consumer", workload, 4, topology::inboxRows,
                () -> topology.published() - topology.inboxRows(), this::killBetweenTheCommits);
        topology.drain();

        assertThat(run.progress()).hasSize(3).doesNotHaveDuplicates().isSorted();
        assertThat(run.backlogs()).hasSize(3).allSatisfy(b -> assertThat(b).isPositive());
        assertThat(uncommitted).hasSize(3);
        // Everything after the last committed offset came back to the consumer running now, and each of
        // those rows was skipped, nothing else.
        double duplicates = topology.metric("consumer", DUPLICATES);
        log.info("Duplicates skipped since the last restart: {}", duplicates);
        assertThat(duplicates).isEqualTo(lastGap);
        assertAllAnswered(run.outcomes(), TRANSFERS);
        assertThat(topology.inboxRows()).isEqualTo(topology.published());
        CheckReport report = check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }

    /**
     * Takes the consumer frozen with work outstanding. Cuts it off Kafka, thaws it and waits for it to
     * commit rows to the database, which it can then no longer follow with an offset commit. Kills it
     * there and checks that no committed offset covers any row it applied while cut off. A consumer
     * with nothing fetched applies nothing while cut off, so that case lets it reach Kafka again,
     * waits for it to fetch and tries again, a bounded number of times.
     */
    private void killBetweenTheCommits(String app) {
        long inboxBefore = 0;
        boolean applied = false;
        int attempt = 1;
        for (; !applied; attempt++) {
            gap();
            topology.cutFromKafka(app);
            inboxBefore = topology.inboxRows();
            topology.unpause(app);
            applied = awaitInboxAbove(inboxBefore, WINDOW_WAIT);
            if (!applied) {
                assertThat(attempt)
                        .as("the consumer applied no rows while cut off from Kafka; one that commits offsets"
                                + " before the database blocks there")
                        .isLessThan(CUT_ATTEMPTS);
                topology.reconnectToKafka(app);
                long inboxNow = topology.inboxRows();
                assertThat(awaitInboxAbove(inboxNow, RECOVERY_WAIT))
                        .as("consumer progress within %s of reaching Kafka again", RECOVERY_WAIT).isTrue();
                topology.pause(app);
            }
        }
        topology.kill(app);
        topology.awaitExited(app);
        // The consumer is dead and was cut off before it applied these rows: nothing of it is in flight.
        long rows = topology.inboxRows() - inboxBefore;
        long committed = topology.committedOffsets();
        log.info("Consumer killed on cut {} after applying {} rows while cut off from Kafka; committed offsets {}, inbox rows before the cut {}",
                attempt - 1, rows, committed, inboxBefore);
        assertThat(committed).as("committed offsets after the kill; above the inbox rows before the cut means"
                + " an offset was committed for a row applied while cut off").isLessThanOrEqualTo(inboxBefore);
        uncommitted.add(rows);
        lastGap = gap();
        topology.reconnectToKafka(app);
        topology.startStoppedApp(app);
    }

    /**
     * Database rows applied without a committed offset. Never negative: offsets ahead of the database
     * mean an offset was committed before its rows, and a crash there loses them.
     */
    private long gap() {
        long gap = topology.inboxRows() - topology.committedOffsets();
        assertThat(gap).as("inbox rows minus committed offsets; negative means offsets ran ahead of the database")
                .isNotNegative();
        return gap;
    }

    private boolean awaitInboxAbove(long rows, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < deadline) {
            if (topology.inboxRows() > rows) {
                return true;
            }
            DeliveryTopology.sleep(Duration.ofMillis(10));
        }
        return false;
    }
}
