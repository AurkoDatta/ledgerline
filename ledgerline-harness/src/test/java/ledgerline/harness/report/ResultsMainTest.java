package ledgerline.harness.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
        Path fixture = RESOURCES.resolve("fixture");
        try (Stream<Path> files = Files.walk(fixture)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path target = repo.resolve(fixture.relativize(file));
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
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
                .contains("| Mutation runs | [violations detected in 1 of 1](results/runs) |")
                .contains("| Mutation runs, commit-offset-first | [violations detected in 0 of 1](results/runs) |");
    }
}
