package ledgerline.harness.nemesis;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import ledgerline.harness.schedule.FaultEntry;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.topology.HarnessTopology;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NemesisBurstTest {

    @TempDir
    Path dir;

    /** A client that reads a wrong endpoint can run out of memory, which is an Error, not an exception. */
    @Test
    void aBurstThatRunsOutOfMemoryIsLoggedAsAFailedFault() throws Exception {
        Bursts failing = new Bursts() {
            @Override
            public int duplicate(long seed, int count) {
                throw new OutOfMemoryError("Cannot reserve 1213486160 bytes of direct buffer memory");
            }

            @Override
            public int reorder(long seed, int count) {
                return count;
            }
        };
        Path file = dir.resolve("faults.jsonl");
        try (FaultLog log = new FaultLog(file, () -> 0)) {
            Nemesis.ActiveFault fault = new Nemesis(null, failing, log, 1).apply(new FaultEntry(0,
                    FaultKind.DUPLICATE_BURST, HarnessTopology.TOPIC, 0, Map.of("count", 3)));

            assertThat(fault.applied()).isFalse();
            assertThat(log.anyError()).isTrue();
        }
        assertThat(Files.readAllLines(file)).last().asString()
                .contains("\"phase\":\"end\"")
                .contains("OutOfMemoryError: Cannot reserve 1213486160 bytes");
    }

    @Test
    void aFailedFaultWhoseErrorHasNoMessageIsNamedByItsClassAlone() throws Exception {
        Bursts failing = new Bursts() {
            @Override
            public int duplicate(long seed, int count) {
                throw new IllegalStateException();
            }

            @Override
            public int reorder(long seed, int count) {
                return count;
            }
        };
        Path file = dir.resolve("faults.jsonl");
        try (FaultLog log = new FaultLog(file, () -> 0)) {
            new Nemesis(null, failing, log, 1).apply(new FaultEntry(0,
                    FaultKind.DUPLICATE_BURST, HarnessTopology.TOPIC, 0, Map.of("count", 3)));
        }
        assertThat(Files.readAllLines(file)).last().asString().contains("\"IllegalStateException\"");
    }
}
