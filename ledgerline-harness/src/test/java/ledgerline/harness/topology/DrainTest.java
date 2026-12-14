package ledgerline.harness.topology;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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

    @Test
    void aDrainThatCannotReadTheBacklogFailsNamingTheLastReadError() {
        AtomicLong clock = new AtomicLong();
        LongSupplier lag = () -> {
            throw new IllegalStateException("could not read consumer lag", new TimeoutException("no node"));
        };

        assertThatThrownBy(() -> HarnessTopology.drainUntilQuiet(() -> 0, () -> 0, lag, clock::get,
                () -> clock.addAndGet(1_000_000_000L), line -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("could not read the backlog")
                .hasMessageEndingWith("could not read consumer lag: TimeoutException: no node")
                .hasRootCauseMessage("no node");
    }

    @Test
    void aReadErrorWhoseRootCauseHasNoMessageIsNamedByItsClassAlone() {
        AtomicLong clock = new AtomicLong();
        LongSupplier lag = () -> {
            throw new IllegalStateException("could not read consumer lag", new TimeoutException());
        };

        assertThatThrownBy(() -> HarnessTopology.drainUntilQuiet(() -> 0, () -> 0, lag, clock::get,
                () -> clock.addAndGet(1_000_000_000L), line -> { }))
                .hasMessageEndingWith("could not read consumer lag: TimeoutException");
    }

    @Test
    void aWrapperWithoutAMessageIsNamedByItsClass() {
        AtomicLong clock = new AtomicLong();
        LongSupplier lag = () -> {
            throw new IllegalStateException((String) null, new TimeoutException("no node"));
        };

        assertThatThrownBy(() -> HarnessTopology.drainUntilQuiet(() -> 0, () -> 0, lag, clock::get,
                () -> clock.addAndGet(1_000_000_000L), line -> { }))
                .hasMessageEndingWith("last error: IllegalStateException: TimeoutException: no node");
    }
}
