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
 * the broker is taken off the Docker network first: the consumer, thawed, applies the records it has
 * already fetched, commits them to the database and then sends an offset commit that never arrives.
 * It gets the SIGKILL there, and the broker comes back only once the container has exited. Freezing
 * the broker instead would not do: the commit waits in its socket buffer and lands when it thaws.
 *
 * <p>What this proves about the commit order: with the broker cut off, only a consumer that commits
 * to the database before it commits offsets can apply anything new, and every row it applies then is
 * left without a committed offset, which the test checks row for row. A consumer that commits offsets
 * first blocks on that commit and applies nothing, so the kill fails. Or it was frozen between its
 * two commits, with offsets ahead of the database, and the check that the committed offsets never
 * run ahead of the database rows fails. After the drain, every event is applied exactly once and the
 * restarted consumer skipped exactly the rows that came back as duplicates.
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

    /** Applied rows without a committed offset already when the last kill began; they come back too. */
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
        // Everything after the last committed offset came back to the consumer running now: the last
        // kill's rows and the gap before it. Each of them was skipped, and nothing else was.
        double duplicates = topology.metric("consumer", DUPLICATES);
        log.info("Duplicates skipped since the last restart: {}", duplicates);
        assertThat(duplicates).isEqualTo(uncommitted.getLast() + lastGap);
        assertAllAnswered(run.outcomes(), TRANSFERS);
        assertThat(topology.inboxRows()).isEqualTo(topology.published());
        CheckReport report = check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
    }

    /**
     * Takes the consumer frozen with work outstanding. Cuts the broker off the network, thaws the
     * consumer and waits for it to commit rows to the database, which it can then no longer follow with
     * an offset commit. Kills it there, restores the broker and checks that every row it applied has no
     * committed offset. A consumer with nothing fetched applies nothing while cut off, so that case
     * restores the broker, lets the consumer fetch and tries again, a bounded number of times.
     */
    private void killBetweenTheCommits(String app) {
        long gapBefore = settledGap();
        long inboxBefore = 0;
        boolean applied = false;
        int attempt = 1;
        for (; !applied; attempt++) {
            topology.disconnectKafka();
            inboxBefore = topology.inboxRows();
            topology.unpause(app);
            applied = awaitInboxAbove(inboxBefore, WINDOW_WAIT);
            if (!applied) {
                assertThat(attempt)
                        .as("the consumer applied no rows with the broker cut off; one that commits offsets"
                                + " before the database blocks there")
                        .isLessThan(CUT_ATTEMPTS);
                topology.reconnectKafka();
                long inboxNow = topology.inboxRows();
                assertThat(awaitInboxAbove(inboxNow, RECOVERY_WAIT))
                        .as("consumer progress within %s of the broker coming back", RECOVERY_WAIT).isTrue();
                topology.pause(app);
                gapBefore = settledGap();
            }
        }
        topology.kill(app);
        topology.awaitExited(app);
        topology.reconnectKafka();
        DeliveryTopology.sleep(Duration.ofSeconds(1));
        long rows = topology.inboxRows() - inboxBefore;
        long gapAfter = gap();
        log.info("Consumer killed on cut {} after applying {} rows with the broker cut off; {} of them have no committed offset",
                attempt - 1, rows, gapAfter - gapBefore);
        assertThat(gapAfter - gapBefore).as("rows applied with the broker cut off that have no committed offset")
                .isEqualTo(rows);
        uncommitted.add(rows);
        lastGap = gapBefore;
        topology.startStoppedApp(app);
    }

    /** {@link #gap()} once an offset commit already sent has had time to land. */
    private long settledGap() {
        DeliveryTopology.sleep(Duration.ofMillis(200));
        return gap();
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
