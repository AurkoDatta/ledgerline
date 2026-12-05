package ledgerline.harness.topology;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Memory figures from the docker CLI, the same numbers `docker stats` shows a person. */
final class DockerStats {

    private static final Pattern USAGE = Pattern.compile("^([0-9.]+)\\s*([KMG]i?B)");

    private DockerStats() {
    }

    record Snapshot(Map<String, Long> mibByContainer) {
        long totalMiB() {
            return mibByContainer.values().stream().mapToLong(Long::longValue).sum();
        }

        @Override
        public String toString() {
            return mibByContainer + " total " + totalMiB() + " MiB";
        }
    }

    static Snapshot snapshot(HarnessTopology topology) {
        Map<String, String> ids = topology.containerIds();
        List<String> command = new ArrayList<>(List.of("docker", "stats", "--no-stream", "--format",
                "{{.ID}}|{{.MemUsage}}"));
        command.addAll(ids.values());
        Map<String, Long> mib = new LinkedHashMap<>();
        for (String line : run(command).lines().toList()) {
            String[] parts = line.split("\\|", 2);
            ids.forEach((name, id) -> {
                if (id.startsWith(parts[0])) {
                    mib.put(name, toMiB(parts[1]));
                }
            });
        }
        return new Snapshot(mib);
    }

    static long vmMemoryMiB() {
        return Long.parseLong(run(List.of("docker", "info", "--format", "{{.MemTotal}}")).trim()) / (1024 * 1024);
    }

    static int vmCpus() {
        return Integer.parseInt(run(List.of("docker", "info", "--format", "{{.NCPU}}")).trim());
    }

    private static long toMiB(String usage) {
        Matcher m = USAGE.matcher(usage.trim());
        if (!m.find()) {
            return 0;
        }
        double value = Double.parseDouble(m.group(1));
        return switch (m.group(2)) {
            case "GiB", "GB" -> Math.round(value * 1024);
            case "KiB", "KB" -> Math.round(value / 1024);
            default -> Math.round(value);
        };
    }

    private static String run(List<String> command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor() != 0) {
                throw new IllegalStateException(String.join(" ", command) + " failed: " + out);
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("could not run " + command, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
