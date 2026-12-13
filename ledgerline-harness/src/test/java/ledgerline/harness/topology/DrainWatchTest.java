package ledgerline.harness.topology;

import static ledgerline.harness.topology.DrainWatch.State.CAPPED;
import static ledgerline.harness.topology.DrainWatch.State.DRAINED;
import static ledgerline.harness.topology.DrainWatch.State.DRAINING;
import static ledgerline.harness.topology.DrainWatch.State.STALLED;
import static ledgerline.harness.topology.DrainWatch.State.UNREADABLE;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class DrainWatchTest {

    private static final long S = 1_000_000_000L;

    private final DrainWatch watch = new DrainWatch(Duration.ofSeconds(60), Duration.ofMinutes(10), 0);

    @Test
    void drainedOnlyWhenAllThreeAreZeroInTheSamePoll() {
        assertThat(watch.observe(0L, 0L, 5L, 1 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 3L, 0L, 2 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(1L, 0L, 0L, 3 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, 0L, 4 * S)).isEqualTo(DRAINED);
    }

    @Test
    void aSlowButSteadyDrainKeepsGoingPastTwoMinutes() {
        long lag = 200_000;
        for (int second = 1; second <= 118; second++) {
            lag -= 1_700;
            assertThat(watch.observe(0L, 0L, lag, second * S)).as("second %d", second).isEqualTo(DRAINING);
        }
        assertThat(watch.observe(0L, 0L, 0L, 119 * S)).isEqualTo(DRAINED);
    }

    @Test
    void sixtySecondsWithoutANewLowIsStalled() {
        assertThat(watch.observe(0L, 0L, 1_000L, 1 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, 1_000L, 60 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, 1_000L, 61 * S)).isEqualTo(STALLED);
    }

    @Test
    void aValueThatBouncesWithoutANewLowIsNotProgress() {
        assertThat(watch.observe(0L, 0L, 1_000L, 1 * S)).isEqualTo(DRAINING);
        for (int second = 2; second <= 60; second++) {
            long bouncing = second % 2 == 0 ? 1_500L : 1_200L;
            assertThat(watch.observe(0L, 0L, bouncing, second * S)).isEqualTo(DRAINING);
        }
        assertThat(watch.observe(0L, 0L, 1_100L, 61 * S)).as("still above the low of 1000").isEqualTo(STALLED);
    }

    @Test
    void aNewLowRestartsTheStallWindow() {
        watch.observe(0L, 0L, 1_000L, 1 * S);
        assertThat(watch.observe(0L, 0L, 999L, 59 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, 999L, 118 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, 999L, 119 * S)).isEqualTo(STALLED);
    }

    @Test
    void unreadableValuesAreNotProgress() {
        watch.observe(0L, 0L, 1_000L, 1 * S);
        assertThat(watch.observe(0L, null, 0L, 30 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, null, 61 * S)).isEqualTo(UNREADABLE);
    }

    @Test
    void aStallWithACompleteReadingInTheLastSixtySecondsIsStillAStall() {
        watch.observe(0L, 0L, 1_000L, 1 * S);
        assertThat(watch.observe(0L, 0L, 1_000L, 40 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, null, 61 * S)).isEqualTo(STALLED);
    }

    @Test
    void aDrainThatNeverGotACompleteReadingIsUnreadable() {
        assertThat(watch.observe(0L, 0L, null, 1 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, null, 59 * S)).isEqualTo(DRAINING);
        assertThat(watch.observe(0L, 0L, null, 60 * S)).isEqualTo(UNREADABLE);
    }

    @Test
    void theCapWithNoCompleteReadingInTheLastSixtySecondsIsUnreadable() {
        DrainWatch capped = new DrainWatch(Duration.ofSeconds(60), Duration.ofSeconds(90), 0);
        capped.observe(0L, 0L, 1_000L, 30 * S);
        assertThat(capped.observe(0L, 0L, null, 90 * S)).isEqualTo(UNREADABLE);
    }

    @Test
    void theCapEndsEvenASteadyDrain() {
        long lag = 10_000_000;
        DrainWatch.State state = DRAINING;
        for (int second = 1; second <= 600 && state == DRAINING; second++) {
            lag -= 1_000;
            state = watch.observe(0L, 0L, lag, second * S);
        }
        assertThat(state).isEqualTo(CAPPED);
    }
}
