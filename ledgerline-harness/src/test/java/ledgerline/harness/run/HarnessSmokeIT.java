package ledgerline.harness.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import ledgerline.harness.run.RunOutcome.Outcome;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.support.AppImage;
import ledgerline.history.History;
import ledgerline.history.HistoryReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * One whole harness run on the real topology: 30 seconds of faults with kills and latency only, the
 * CI smoke job. Every phase runs and every result file is written and consistent with the others.
 */
@Tag("harness-smoke")
class HarnessSmokeIT {

    private static final long SEED = 20261210L;

    @Test
    void aThirtySecondRunWithKillsAndLatencyPassesAndWritesEveryFile() throws Exception {
        Path repoRoot = RunEnvironment.repoRoot(Path.of(""));
        Path runsDir = Path.of("target", "harness-runs").toAbsolutePath();
        RunSettings settings = new RunSettings(RunSettings.ACCOUNTS, RunSettings.CONCURRENCY, 30_000,
                RunSettings.DUPLICATE_FRACTION, RunSettings.API_POOL, RunEnvironment.dockerCpus(),
                RunEnvironment.dockerMemoryGiB());
        RunPlan plan = RunPlan.fresh(SEED, settings, Optional.empty(), EnumSet.of(FaultKind.KILL, FaultKind.LATENCY));

        HarnessRun.Result result = new HarnessRun(AppImage.IMAGE, repoRoot, runsDir, System.err)
                .execute(plan, List.of("--seed", Long.toString(SEED), "--duration", "30s"));

        Path dir = result.dir();
        for (String file : List.of("run.json", "faults.jsonl", "history.jsonl.gz", "check.json", "summary.json")) {
            assertThat(dir.resolve(file)).as(file).isRegularFile();
        }
        JsonNode summary = RunJson.JSON.readTree(Files.readString(dir.resolve("summary.json")));
        assertThat(result.outcome()).as(summary.toString()).isEqualTo(new RunOutcome(Outcome.PASS, null));
        assertThat(summary.get("outcome").asString()).isEqualTo("PASS");
        assertThat(summary.get("seed").asLong()).isEqualTo(SEED);
        assertThat(summary.get("transfers").asLong()).isPositive();
        assertThat(summary.get("violations").asLong()).isZero();
        assertThat(dir.getFileName().toString()).endsWith("-" + SEED);

        long scheduled = plan.schedule().size();
        long applied = summary.get("faults").get("KILL").asLong() + summary.get("faults").get("LATENCY").asLong();
        assertThat(applied).as("every scheduled fault applied without error").isEqualTo(scheduled);
        assertThat(Files.readAllLines(dir.resolve("faults.jsonl"))).hasSize((int) (2 * scheduled));

        History history = HistoryReader.read(dir.resolve("history.jsonl.gz"));
        assertThat(history.truncated()).isFalse();
        assertThat(summary.get("ops").get("invoked").asLong()).isEqualTo(history.events().stream()
                .filter(e -> e.type() == ledgerline.history.EventType.INVOKE).count());

        // The recorded run replays as the same plan, schedule included.
        assertThat(RunJson.readPlan(dir.resolve("run.json"))).isEqualTo(plan);
        JsonNode run = RunJson.JSON.readTree(Files.readString(dir.resolve("run.json")));
        assertThat(run.get("imageDigests").get("app").asString()).startsWith("sha256:");
        assertThat(run.get("activeSwitches").size()).isZero();
        assertThat(Files.readString(dir.resolve("run.json"))).doesNotContain(repoRoot.toString());
    }
}
