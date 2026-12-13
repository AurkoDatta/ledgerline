package ledgerline.harness.report;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** Every committed run summary and benchmark, in the order of their directory names. */
record Results(List<ResultFile> runs, List<ResultFile> bench) {

    private static final Set<String> OUTCOMES = Set.of("PASS", "FAIL", "INCONCLUSIVE");

    static Results read(Path root) {
        List<ResultFile> runs = files(root, root.resolve("results/runs"), "summary.json");
        if (runs.isEmpty()) {
            throw new IllegalStateException("no run folders under results/runs, so there is nothing to report");
        }
        for (ResultFile run : runs) {
            if (!OUTCOMES.contains(run.text("outcome"))) {
                throw new IllegalStateException(run.path() + " has an unknown outcome " + run.text("outcome"));
            }
        }
        return new Results(runs, files(root, root.resolve("results/bench"), "settings.json"));
    }

    /** A directory without its file is an error: leaving it out would hide a run. */
    private static List<ResultFile> files(Path root, Path parent, String name) {
        if (!Files.isDirectory(parent)) {
            return List.of();
        }
        try (Stream<Path> children = Files.list(parent)) {
            return children.filter(Files::isDirectory).sorted().map(dir -> {
                Path file = dir.resolve(name);
                if (!Files.isRegularFile(file)) {
                    throw new IllegalStateException(root.relativize(dir) + " has no " + name);
                }
                return ResultFile.read(root, file);
            }).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + parent, e);
        }
    }
}
