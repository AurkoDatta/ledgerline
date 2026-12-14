package ledgerline.harness.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import ledgerline.harness.run.RunOutcome.Outcome;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.support.AppImage;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * The failure paths of a whole run on the real topology: a setup that cannot start and a harness
 * crash after the workload. Each must end with all five files, the right reason, the error on stderr
 * and in error.txt, and no local path in anything written.
 */
@Tag("harness-checks")
class HarnessFailureIT {

    private static final List<String> FILES =
            List.of("run.json", "faults.jsonl", "history.jsonl.gz", "check.json", "summary.json", "error.txt");

    @TempDir
    Path work;

    @Test
    void aSetupThatCannotStartIsInconclusiveSetupWithItsErrorRecorded() throws Exception {
        Path repo = work.resolve("repo");
        Path roles = repo.resolve("deploy/postgres/initdb/01-roles.sql");
        Files.createDirectories(roles.getParent());
        Files.writeString(roles, "THIS IS NOT SQL;\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        HarnessRun.Result result = new HarnessRun(AppImage.IMAGE, repo, work.resolve("runs"),
                new PrintStream(err, true, StandardCharsets.UTF_8))
                .execute(plan(12), List.of("--seed", "12", "--duration", "5s"));

        assertThat(result.outcome()).as(err.toString(StandardCharsets.UTF_8))
                .isEqualTo(new RunOutcome(Outcome.INCONCLUSIVE, "setup"));
        assertFiles(result.dir(), repo);
        assertThat(Files.readString(result.dir().resolve("error.txt"))).startsWith("Setup failed:");
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("errors:", "Setup failed:");
    }

    @Test
    void aCrashAfterTheWorkloadIsInconclusiveHarnessErrorAndStillCountsTransfers() throws Exception {
        Path repo = RunEnvironment.repoRoot(Path.of(""));
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        HarnessRun.Result result = new HarnessRun(AppImage.IMAGE, repo, work.resolve("runs"),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                ctx -> {
                    throw new IllegalStateException("checker broke on purpose");
                })
                .execute(plan(13), List.of("--seed", "13", "--duration", "5s"));

        assertThat(result.outcome()).as(err.toString(StandardCharsets.UTF_8))
                .isEqualTo(new RunOutcome(Outcome.INCONCLUSIVE, "harness-error"));
        assertFiles(result.dir(), repo);
        JsonNode summary = RunJson.JSON.readTree(Files.readString(result.dir().resolve("summary.json")));
        assertThat(summary.get("transfers").asLong()).as("transfers counted despite the crash").isPositive();
        assertThat(summary.get("ops").get("invoked").asLong()).isPositive();
        assertThat(Files.readString(result.dir().resolve("error.txt")))
                .startsWith("The harness crashed after the workload started:")
                .contains("checker broke on purpose");
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("checker broke on purpose");
    }

    @Test
    void anUnreadableBacklogIsHarnessErrorAndTheHistoryIsStillRead() throws Exception {
        Path repo = RunEnvironment.repoRoot(Path.of(""));
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        HarnessRun.Result result = new HarnessRun(AppImage.IMAGE, repo, work.resolve("runs"),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                ctx -> {
                    throw new AssertionError("an undrained run is not checked");
                },
                (topology, clientInFlight, progress) -> {
                    throw new IllegalStateException("could not read the backlog, on purpose");
                })
                .execute(plan(14), List.of("--seed", "14", "--duration", "5s"));

        assertThat(result.outcome()).as(err.toString(StandardCharsets.UTF_8))
                .isEqualTo(new RunOutcome(Outcome.INCONCLUSIVE, "harness-error"));
        assertFiles(result.dir(), repo);
        JsonNode summary = RunJson.JSON.readTree(Files.readString(result.dir().resolve("summary.json")));
        assertThat(summary.get("ops").get("invoked").asLong()).as("history read after the drain failed").isPositive();
        assertThat(Files.readString(result.dir().resolve("error.txt")))
                .contains("could not read the backlog, on purpose");
    }

    private static RunPlan plan(long seed) {
        RunSettings settings = new RunSettings(RunSettings.ACCOUNTS, RunSettings.CONCURRENCY, 5_000,
                RunSettings.DUPLICATE_FRACTION, RunSettings.API_POOL, 14, 7.75);
        return RunPlan.fresh(seed, settings, Optional.empty(), EnumSet.of(FaultKind.LATENCY));
    }

    private static void assertFiles(Path dir, Path repo) throws Exception {
        String home = System.getProperty("user.home");
        for (String file : FILES) {
            assertThat(dir.resolve(file)).as(file).isRegularFile();
            if (!file.endsWith(".gz")) {
                assertThat(Files.readString(dir.resolve(file))).as(file)
                        .doesNotContain(repo.toAbsolutePath().toString())
                        .doesNotContain(home);
            }
        }
        JsonNode summary = RunJson.JSON.readTree(Files.readString(dir.resolve("summary.json")));
        assertThat(summary.get("outcome").asString()).isEqualTo("INCONCLUSIVE");
    }
}
