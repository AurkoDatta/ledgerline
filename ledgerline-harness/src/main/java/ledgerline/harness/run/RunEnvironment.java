package ledgerline.harness.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.github.dockerjava.api.model.Info;
import org.testcontainers.DockerClientFactory;

/** Facts about where a run happens: the repository it runs from and the Docker VM it runs on. */
final class RunEnvironment {

    static final String UNKNOWN = "unknown";
    private static final Path ROLES = Path.of("deploy", "postgres", "initdb", "01-roles.sql");

    private RunEnvironment() {
    }

    /** The repository root: the nearest folder at or above {@code start} that holds the roles script. */
    static Path repoRoot(Path start) {
        for (Path dir = start.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve(ROLES))) {
                return dir;
            }
        }
        throw new IllegalStateException("run the harness from inside the repository: no " + ROLES + " above " + start);
    }

    static Path rolesSql(Path repoRoot) {
        return repoRoot.resolve(ROLES);
    }

    static String gitCommit(Path repoRoot) {
        String out = git(repoRoot, "rev-parse", "--short", "HEAD");
        return out.isBlank() ? UNKNOWN : out.strip();
    }

    /** True when tracked files differ from the commit, so the run's code is not exactly that commit. */
    static boolean gitDirty(Path repoRoot) {
        return !git(repoRoot, "status", "--porcelain", "--untracked-files=no").isBlank();
    }

    static int dockerCpus() {
        return dockerInfo().getNCPU();
    }

    static double dockerMemoryGiB() {
        double gib = dockerInfo().getMemTotal() / (1024.0 * 1024 * 1024);
        return Math.round(gib * 100) / 100.0;
    }

    private static Info dockerInfo() {
        return DockerClientFactory.instance().client().infoCmd().exec();
    }

    /** Empty output when git is missing or fails; the run records "unknown" rather than stopping. */
    private static String git(Path repoRoot, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", repoRoot.toString()));
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.waitFor() == 0 ? out : "";
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }
}
