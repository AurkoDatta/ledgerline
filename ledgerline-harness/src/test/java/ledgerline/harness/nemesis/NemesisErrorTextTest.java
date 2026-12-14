package ledgerline.harness.nemesis;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ledgerline.harness.schedule.FaultEntry;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.topology.HarnessTopology;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How a failed fault and a failed heal step read; neither needs containers. */
class NemesisErrorTextTest {

    @TempDir
    Path dir;

    @Test
    void aFaultThatFailsToStartWithoutAMessageIsNamedByItsClass() throws Exception {
        Map<String, Object> unreadable = new HashMap<>() {
            @Override
            public Object get(Object key) {
                throw new IllegalStateException();
            }
        };
        Path file = dir.resolve("faults.jsonl");
        try (FaultLog log = new FaultLog(file, () -> 0)) {
            new Nemesis(null, null, log, 1).apply(
                    new FaultEntry(0, FaultKind.DUPLICATE_BURST, HarnessTopology.TOPIC, 0, unreadable));
        }

        assertThat(Files.readAllLines(file)).singleElement().asString()
                .contains("\"phase\":\"start\"")
                .contains("\"error\":\"IllegalStateException\"");
    }

    /** Every heal step fails here, because there is no topology to reach. */
    @Test
    void aHealStepThatFailsIsReportedWithTheClassOfItsError() {
        List<String> errors;
        try (FaultLog log = new FaultLog(dir.resolve("faults.jsonl"), () -> 0)) {
            errors = new Nemesis(null, null, log, 1).healAll(Duration.ZERO);
        }

        assertThat(errors).isNotEmpty().allSatisfy(error -> assertThat(error).contains(": NullPointerException: "));
    }
}
