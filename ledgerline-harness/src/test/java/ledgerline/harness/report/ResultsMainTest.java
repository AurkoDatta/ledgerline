package ledgerline.harness.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ResultsMainTest {

    private static final Path RESOURCES = Path.of("src", "test", "resources", "report");
    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path repo;

    @BeforeEach
    void copyFixture() throws IOException {
        copy("fixture");
    }

    private void copy(String name) throws IOException {
        Path fixture = RESOURCES.resolve(name);
        try (Stream<Path> files = Files.walk(fixture)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path target = repo.resolve(fixture.relativize(file));
                Files.createDirectories(target.getParent());
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private void generate(Clock clock) {
        ResultsMain.generate(repo, "abc1234", clock);
    }

    private String read(String path) throws IOException {
        return Files.readString(repo.resolve(path));
    }

    private JsonNode results() throws IOException {
        return JsonMapper.builder().build().readTree(read("docs/data/results.json"));
    }

    @Test
    void writesExactlyTheExpectedReadmeAndResultsJson() throws IOException {
        generate(FIXED);
        assertThat(read("README.md")).isEqualTo(Files.readString(RESOURCES.resolve("expected/README.md")));
        assertThat(read("docs/data/results.json"))
                .isEqualTo(Files.readString(RESOURCES.resolve("expected/results.json")));
    }

    @Test
    void mutationRunsNeverReachTheHeadline() throws IOException {
        generate(FIXED);
        JsonNode headline = results().get("headline");
        assertThat(headline.get("transfers").asLong()).isEqualTo(15_060);
        assertThat(headline.get("passRuns").asInt()).isEqualTo(1);
        assertThat(headline.get("failRuns").asInt()).isEqualTo(1);
        assertThat(headline.get("violations").asInt()).isEqualTo(2);
        assertThat(results().get("ops").get("invoked").asLong()).isEqualTo(28_430);
        assertThat(results().get("mutation").get("detected").asInt()).isEqualTo(1);
        assertThat(results().get("mutation").get("runs").asInt()).isEqualTo(2);
    }

    @Test
    void pagesLinksUseBlobMainAndReadmeLinksAreRelative() throws IOException {
        generate(FIXED);
        assertThat(results().get("runs").get(0).get("link").asString()).isEqualTo(
                "https://github.com/AurkoDatta/ledgerline/blob/main/results/runs/20261205T101500Z-1/summary.json");
        assertThat(results().get("bench").get(0).get("link").asString()).isEqualTo(
                "https://github.com/AurkoDatta/ledgerline/blob/main/results/bench/20261206T090000Z/settings.json");
        assertThat(read("README.md")).doesNotContain("https://");
    }

    @Test
    void runningAgainLaterWithNothingNewGivesIdenticalFiles() throws IOException {
        generate(FIXED);
        String readme = read("README.md");
        String json = read("docs/data/results.json");
        generate(Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC));
        assertThat(read("README.md")).isEqualTo(readme);
        assertThat(read("docs/data/results.json")).isEqualTo(json);
    }

    @Test
    void aReadmeWithoutMarkersFailsClearlyAndWritesNothing() throws IOException {
        Files.writeString(repo.resolve("README.md"), "# no markers\n<!-- results:begin -->\n");
        assertThatThrownBy(() -> generate(FIXED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("<!-- results:end -->");
        assertThat(read("README.md")).isEqualTo("# no markers\n<!-- results:begin -->\n");
        assertThat(repo.resolve("docs/data/results.json")).doesNotExist();
    }

    @Test
    void anEndMarkerAboveTheBeginMarkerFailsAndWritesNothing() throws IOException {
        String reversed = "<!-- results:end -->\nkept\n<!-- results:begin -->\n";
        Files.writeString(repo.resolve("README.md"), reversed);
        assertThatThrownBy(() -> generate(FIXED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("followed later by");
        assertThat(read("README.md")).isEqualTo(reversed);
        assertThat(repo.resolve("docs/data/results.json")).doesNotExist();
    }

    @Test
    void aRunWithoutASummaryFailsInsteadOfBeingLeftOut() throws IOException {
        Files.createDirectories(repo.resolve("results/runs/20261205T110000Z-9"));
        assertThatThrownBy(() -> generate(FIXED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("20261205T110000Z-9");
    }

    @Test
    void aSummaryWithAMissingFieldOrUnknownOutcomeFailsNamingTheFile() throws IOException {
        Path summary = repo.resolve("results/runs/20261205T101500Z-1/summary.json");
        String original = Files.readString(summary);
        Files.writeString(summary, original.replace("\"transfers\"", "\"transfer_count\""));
        assertThatThrownBy(() -> generate(FIXED)).hasMessageContaining("20261205T101500Z-1")
                .hasMessageContaining("transfers");
        Files.writeString(summary, original.replace("\"PASS\"", "\"OK\""));
        assertThatThrownBy(() -> generate(FIXED)).hasMessageContaining("outcome");
    }

    @Test
    void withNoBenchmarkTheReadmeSaysItWasNotMeasured() throws IOException {
        Files.delete(repo.resolve("results/bench/20261206T090000Z/settings.json"));
        Files.delete(repo.resolve("results/bench/20261206T090000Z"));
        generate(FIXED);
        assertThat(read("README.md")).contains("| Sustained transfers per second and client-side p99 | not measured |");
    }

    @Test
    void latencyBelowTenMillisecondsKeepsOneDecimal() throws IOException {
        Path settings = repo.resolve("results/bench/20261206T090000Z/settings.json");
        Files.writeString(settings,
                Files.readString(settings).replace("\"sustainedP99Ms\": 12.5", "\"sustainedP99Ms\": 4"));
        generate(FIXED);
        assertThat(read("README.md")).contains("per second, p99 4.0 ms]");
    }

    @Test
    void theOptionalOffsetMutationGetsItsOwnRow() throws IOException {
        Path summary = repo.resolve("results/runs/20261205T103500Z-5/summary.json");
        Files.writeString(summary, Files.readString(summary).replace("\"skip-inbox\"", "\"commit-offset-first\""));
        generate(FIXED);
        assertThat(read("README.md"))
                .contains("| Mutation runs | [violations detected in 1 of 1 run that reached a verdict](results/runs) |")
                .contains("| Mutation runs, commit-offset-first | [violations detected in 0 of 1 run that reached a verdict](results/runs) |");
    }

    @Test
    void realRunsWithoutAVerdictStayOutsideXOfYAndAreListedWithReasonAndSeed() throws IOException {
        try (Stream<Path> paths = Files.walk(repo.resolve("results"))) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
        copy("real");
        generate(FIXED);
        assertThat(read("README.md"))
                .contains("| Runs (PASS / FAIL / INCONCLUSIVE) | [0 / 0 / 2](results/runs); inconclusive: fault not applied, seeds 1030, 1037 |")
                .contains("| Mutation runs | [violations detected in 2 of 2 runs that reached a verdict](results/runs); "
                        + "2 inconclusive (drain timeout), seeds 6108, 6112 |")
                .contains("| Mutation runs, commit-offset-first | [violations detected in 0 of 1 run that reached a verdict](results/runs) |")
                .contains("20261213T060250Z-6108/summary.json): INCONCLUSIVE (drain timeout), mutation skip-idempotency, "
                        + "no verdict\n");
        JsonNode results = results();
        assertThat(seeds(results.get("headline").get("inconclusive"))).containsExactly(1030L, 1037L);
        assertThat(results.get("headline").get("inconclusive").get(0).get("reason").asString()).isEqualTo("nemesis");
        JsonNode mutation = results.get("mutation");
        assertThat(mutation.get("runs").asInt()).isEqualTo(2);
        assertThat(mutation.get("detected").asInt()).isEqualTo(2);
        assertThat(seeds(mutation.get("inconclusive"))).containsExactly(6108L, 6112L);
        JsonNode idempotency = mutation.get("byKind").get("skip-idempotency");
        assertThat(idempotency.get("runs").asInt()).isEqualTo(1);
        assertThat(idempotency.get("inconclusive").get(0).get("reason").asString()).isEqualTo("drain-timeout");
        assertThat(idempotency.get("inconclusive").get(1).get("runId").asString()).isEqualTo("20261213T061823Z-6112");
    }

    @Test
    void aMutationRunWithANullVerdictIsInconclusiveEvenWhenItPassed() throws IOException {
        Path summary = repo.resolve("results/runs/20261205T103500Z-5/summary.json");
        Files.writeString(summary, Files.readString(summary).replace("\"mutationDetected\": false", "\"mutationDetected\": null"));
        generate(FIXED);
        assertThat(read("README.md"))
                .contains("| Mutation runs | [violations detected in 1 of 1 run that reached a verdict](results/runs); 1 inconclusive (no verdict), seed 5 |")
                .contains("PASS, mutation skip-inbox, no verdict\n");
        assertThat(results().get("mutation").get("byKind").get("skip-inbox").get("runs").asInt()).isZero();
    }

    @Test
    void anInconclusiveMutationRunIsLeftOutEvenWhenItsVerdictIsFalse() throws IOException {
        Path summary = repo.resolve("results/runs/20261205T103500Z-5/summary.json");
        Files.writeString(summary, Files.readString(summary)
                .replace("\"outcome\": \"PASS\"", "\"outcome\": \"INCONCLUSIVE\"")
                .replace("\"inconclusiveReason\": null", "\"inconclusiveReason\": \"harness-error\""));
        generate(FIXED);
        assertThat(read("README.md"))
                .contains("| Mutation runs | [violations detected in 1 of 1 run that reached a verdict](results/runs); 1 inconclusive (harness error), seed 5 |")
                .contains("INCONCLUSIVE (harness error), mutation skip-inbox, no verdict\n");
        assertThat(results().get("mutation").get("byKind").get("skip-inbox").get("runs").asInt()).isZero();
    }

    /** Writes a mutation run that ended without a verdict, based on the fixture's run 4. */
    private void unverdicted(int seed, String mutation, String reason) throws IOException {
        Path folder = repo.resolve("results/runs/20261205T11%02d00Z-%d".formatted(seed, seed));
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("summary.json"), read("results/runs/20261205T103000Z-4/summary.json")
                .replace("\"seed\": 4", "\"seed\": " + seed)
                .replace("\"skip-idempotency\"", "\"" + mutation + "\"")
                .replace("\"outcome\": \"FAIL\"", "\"outcome\": \"INCONCLUSIVE\"")
                .replace("\"inconclusiveReason\": null", "\"inconclusiveReason\": \"" + reason + "\"")
                .replace("\"mutationDetected\": true", "\"mutationDetected\": null"));
    }

    private void removeRun(String name) throws IOException {
        Files.delete(repo.resolve("results/runs/" + name + "/summary.json"));
        Files.delete(repo.resolve("results/runs/" + name));
    }

    /** Replaces both mutation runs of the fixture with runs that ended without a verdict. */
    private void onlyUnverdictedMutationRuns(String reason, int... seeds) throws IOException {
        for (int seed : seeds) {
            unverdicted(seed, "skip-inbox", reason);
        }
        removeRun("20261205T103000Z-4");
        removeRun("20261205T103500Z-5");
    }

    @Test
    void whenNoMutationRunReachedAVerdictTheRowSaysSoWithReasonAndSeed() throws IOException {
        onlyUnverdictedMutationRuns("drain-timeout", 6, 7);
        generate(FIXED);
        assertThat(read("README.md"))
                .contains("| Mutation runs | [no run reached a verdict](results/runs); "
                        + "2 inconclusive (drain timeout), seeds 6, 7 |")
                .doesNotContain("0 of 0");
    }

    @Test
    void seedsWithoutAVerdictAreGroupedByReasonWithAtMostThreeEach() throws IOException {
        unverdicted(11, "skip-inbox", "setup");
        onlyUnverdictedMutationRuns("drain-timeout", 6, 7, 8, 9, 10);
        generate(FIXED);
        assertThat(read("README.md")).contains("| Mutation runs | [no run reached a verdict](results/runs); "
                + "5 inconclusive (drain timeout), seeds 6, 7, 8 and 2 more; 1 (setup failed), seed 11 |");
    }

    @Test
    void withNoMutationRunsTheRowSaysThereAreNoneYet() throws IOException {
        removeRun("20261205T103000Z-4");
        removeRun("20261205T103500Z-5");
        generate(FIXED);
        assertThat(read("README.md"))
                .contains("| Mutation runs | [no mutation runs yet](results/runs) |")
                .doesNotContain("0 of 0")
                .doesNotContain("Mutation runs, commit-offset-first");
    }

    @Test
    void withOnlyOffsetCommitRunsTheMainRowNamesWhatWasNotRun() throws IOException {
        unverdicted(6, "commit-offset-first", "drain-timeout");
        removeRun("20261205T103000Z-4");
        removeRun("20261205T103500Z-5");
        generate(FIXED);
        assertThat(read("README.md")).contains("| Mutation runs | "
                + "[no runs with idempotency or inbox dedupe switched off yet](results/runs) |");
    }

    @Test
    void theOptionalRowAlsoSaysWhenNoRunReachedAVerdict() throws IOException {
        unverdicted(6, "commit-offset-first", "harness-error");
        generate(FIXED);
        assertThat(read("README.md")).contains("| Mutation runs, commit-offset-first | "
                + "[no run reached a verdict](results/runs); 1 inconclusive (harness error), seed 6 |");
    }

    @Test
    void aVerdictThatIsNotTrueFalseOrNullFailsNamingTheFile() throws IOException {
        Path summary = repo.resolve("results/runs/20261205T103500Z-5/summary.json");
        Files.writeString(summary, Files.readString(summary)
                .replace("\"mutationDetected\": false", "\"mutationDetected\": \"yes\""));
        assertThatThrownBy(() -> generate(FIXED)).hasMessageContaining("20261205T103500Z-5")
                .hasMessageContaining("mutationDetected");
    }

    private static List<Long> seeds(JsonNode inconclusive) {
        return inconclusive.valueStream().map(run -> run.get("seed").asLong()).toList();
    }

    @Test
    void proseThatNamesTheMarkersIsLeftAlone() throws IOException {
        String prose = "The table sits between `<!-- results:begin -->` and `<!-- results:end -->`.\n\n";
        Files.writeString(repo.resolve("README.md"), prose + read("README.md"));
        generate(FIXED);
        assertThat(read("README.md"))
                .isEqualTo(prose + Files.readString(RESOURCES.resolve("expected/README.md")));
    }

    @Test
    void aSecondMarkerLineFailsAndWritesNothing() throws IOException {
        String readme = read("README.md") + "<!-- results:begin -->\n";
        Files.writeString(repo.resolve("README.md"), readme);
        assertThatThrownBy(() -> generate(FIXED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("<!-- results:begin -->");
        assertThat(read("README.md")).isEqualTo(readme);
        assertThat(repo.resolve("docs/data/results.json")).doesNotExist();
    }

    @Test
    void withNoRunsNothingIsWritten() throws IOException {
        String readme = read("README.md");
        try (Stream<Path> files = Files.walk(repo.resolve("results/runs"))) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
        assertThatThrownBy(() -> generate(FIXED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("results/runs");
        assertThat(read("README.md")).isEqualTo(readme);
        assertThat(repo.resolve("docs/data/results.json")).doesNotExist();
    }
}
