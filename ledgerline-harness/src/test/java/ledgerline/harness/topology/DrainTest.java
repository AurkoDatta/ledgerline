package ledgerline.harness.topology;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.Test;

class DrainTest {

    @Test
    void drainedOnlyWhenAllThreeLegsAreZero() {
        assertThat(HarnessTopology.drainedNow(() -> 0, () -> 0, () -> 0)).isTrue();
        assertThat(HarnessTopology.drainedNow(() -> 0, () -> 1, () -> 0)).isFalse();
        assertThat(HarnessTopology.drainedNow(() -> 0, () -> 0, () -> 3)).isFalse();
    }

    @Test
    void requestsStillInFlightMeanNotDrainedWithoutAskingTheDatabaseOrKafka() {
        AtomicInteger reads = new AtomicInteger();
        LongSupplier counted = () -> {
            reads.incrementAndGet();
            return 0;
        };

        assertThat(HarnessTopology.drainedNow(() -> 2, counted, counted)).isFalse();
        assertThat(reads).hasValue(0);
    }
}
