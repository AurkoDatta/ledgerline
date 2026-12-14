package ledgerline.harness.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import ledgerline.harness.run.RunOutcome;
import org.junit.jupiter.api.Test;

class RunTableTest {

    private static final Path RUNS = Path.of("src", "test", "resources", "report", "real", "results", "runs");
    private static final List<String> SHARED = List.of("Runs (PASS / FAIL / INCONCLUSIVE)", "Transfers across PASS runs",
            "Invariant violations", "Mutation runs", "Mutation runs, commit-offset-first");

    @Test
    void theReadmeReasonTableShowsTheCodeRunFilesHoldNextToEachLabel() throws IOException {
        String readme = Files.readString(Path.of("..", "README.md"));

        for (String code : List.of(RunOutcome.SETUP, RunOutcome.NEMESIS, RunOutcome.DRAIN_TIMEOUT,
                RunOutcome.HISTORY_TRUNCATED, RunOutcome.HARNESS_ERROR)) {
            assertThat(readme).contains("\n| " + ReadmeBlock.label(code) + " | `" + code + "` |");
        }
    }

    @Test
    void theTotalsUseTheSameWordsAndFiguresAsTheReadmeBlock() throws IOException {
        List<Path> dirs;
        try (Stream<Path> children = Files.list(RUNS)) {
            dirs = children.sorted().toList();
        }
        String table = RunTable.render(dirs);
        String block = ReadmeBlock.render(Results.read(RUNS.getParent().getParent()),
                Totals.of(dirs.stream().map(d -> ResultFile.read(RUNS, d.resolve("summary.json"))).toList()));

        for (String measure : SHARED) {
            String row = block.lines().filter(l -> l.startsWith("| " + measure + " |")).findFirst().orElseThrow();
            String result = row.substring(("| " + measure + " | ").length(), row.length() - 2)
                    .replaceAll("\\[([^]]*)]\\([^)]*\\)", "$1");
            assertThat(table).contains("\n" + measure + ": " + result + "\n");
        }
        assertThat(table).contains("1030                  INCONCLUSIVE")
                .contains("Mutation runs: violations detected in 2 of 2 runs that reached a verdict; "
                        + "2 inconclusive (drain timeout), seeds 6108, 6112\n");
    }

    @Test
    void aMutationCampaignWithNoVerdictIsNotPrintedAsZeroOfZero() {
        String table = RunTable.render(List.of(
                RUNS.resolve("20261213T060250Z-6108"), RUNS.resolve("20261213T061823Z-6112")));

        assertThat(table)
                .contains("Mutation runs: no run reached a verdict; 2 inconclusive (drain timeout), seeds 6108, 6112\n")
                .doesNotContain("0 of 0");
    }
}
