package ledgerline.harness.report;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.temporal.ChronoUnit;

/**
 * Rewrites the README results block and {@code docs/data/results.json} from the committed result
 * files. Run from the repository root: {@code ResultsMain [--commit <hash>]}.
 */
public final class ResultsMain {

    private ResultsMain() {}

    public static void main(String[] args) {
        if (args.length != 0 && !(args.length == 2 && args[0].equals("--commit"))) {
            throw new IllegalArgumentException("usage: ResultsMain [--commit <hash>]");
        }
        generate(Path.of("").toAbsolutePath(), args.length == 2 ? args[1] : null, Clock.systemUTC());
    }

    /** Both outputs are rendered before either is written, so a bad input changes nothing. */
    static void generate(Path root, String resultsCommit, Clock clock) {
        Results results = Results.read(root);
        Totals totals = Totals.of(results.runs());
        Path readmeFile = root.resolve("README.md");
        Path jsonFile = root.resolve("docs/data/results.json");
        try {
            String readme = ReadmeBlock.splice(Files.readString(readmeFile), ReadmeBlock.render(results, totals));
            String json = json(jsonFile, results, totals, resultsCommit, clock);
            Files.createDirectories(jsonFile.getParent());
            Files.writeString(jsonFile, json);
            Files.writeString(readmeFile, readme);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write the results", e);
        }
    }

    /** Keeps the old time when nothing else changed, so running twice gives identical files. */
    private static String json(Path file, Results results, Totals totals, String commit, Clock clock)
            throws IOException {
        if (Files.isRegularFile(file)) {
            String old = Files.readString(file);
            String again = ResultsJson.render(results, totals, commit, ResultsJson.generatedAt(old));
            if (again.equals(old)) {
                return old;
            }
        }
        return ResultsJson.render(results, totals, commit, clock.instant().truncatedTo(ChronoUnit.SECONDS).toString());
    }
}
