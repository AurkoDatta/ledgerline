package ledgerline.harness.report;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The results table in the README, between two markers that are the only part rewritten. */
final class ReadmeBlock {

    private static final String BEGIN = "<!-- results:begin -->";
    private static final String END = "<!-- results:end -->";
    /** Totals come from many files, so they link to the directory that holds them all. */
    private static final String RUNS = "results/runs";

    private ReadmeBlock() {}

    static String splice(String readme, String block) {
        int begin = markerLine(readme, BEGIN);
        int end = markerLine(readme, END);
        if (end < begin) {
            throw needsMarkers();
        }
        return readme.substring(0, begin + BEGIN.length()) + "\n" + block + readme.substring(end);
    }

    /** Where the one line holding only the marker starts, so prose that names a marker is not one. */
    private static int markerLine(String readme, String marker) {
        Matcher line = Pattern.compile("(?m)^" + Pattern.quote(marker) + "$").matcher(readme);
        if (!line.find()) {
            throw needsMarkers();
        }
        int start = line.start();
        if (line.find()) {
            throw needsMarkers();
        }
        return start;
    }

    private static IllegalStateException needsMarkers() {
        return new IllegalStateException(
                "README.md needs exactly one line " + BEGIN + " followed later by exactly one line " + END);
    }

    static String render(Results results, Totals totals) {
        StringBuilder out = new StringBuilder("| Measure | Result |\n|---|---|\n");
        row(out, "Runs (PASS / FAIL / INCONCLUSIVE)", link(
                count(totals.passRuns()) + " / " + count(totals.failRuns()) + " / " + count(totals.inconclusiveRuns()))
                + (totals.inconclusive().isEmpty() ? "" : "; inconclusive" + reasons(totals.inconclusive())));
        row(out, "Transfers across PASS runs", link(count(totals.transfers())));
        row(out, "Faults applied", link(totals.faultsByKind().entrySet().stream()
                .map(e -> e.getKey() + " " + count(e.getValue()))
                .collect(Collectors.joining(", "))));
        row(out, "Client operations ok / fail / indefinite", link(count(totals.ops().get("ok")) + " / "
                + count(totals.ops().get("fail")) + " / " + count(totals.ops().get("info"))));
        row(out, "Keys still indefinite after retries: total, applied, not applied", link(count(totals.keys().get("unsettled")) + ", "
                + count(totals.keys().get("applied")) + ", " + count(totals.keys().get("notApplied"))));
        row(out, "Invariant violations", link(count(totals.violations())));
        row(out, "Mutation runs", detection(totals.requiredMutations()));
        Totals.Detection optional = totals.mutations().get(Totals.OPTIONAL_MUTATION);
        if (optional != null) {
            row(out, "Mutation runs, " + Totals.OPTIONAL_MUTATION, detection(optional));
        }
        row(out, "Sustained transfers per second and client-side p99", bench(results.bench()));
        return out.append(runList(results.runs())).toString();
    }

    private static void row(StringBuilder out, String measure, String result) {
        out.append("| ").append(measure).append(" | ").append(result).append(" |\n");
    }

    private static String link(String text) {
        return "[" + text + "](" + RUNS + ")";
    }

    private static String count(long value) {
        return String.format(Locale.US, "%,d", value);
    }

    /** Runs without a verdict stay outside "X of Y" and follow it with their reasons and seeds. */
    private static String detection(Totals.Detection d) {
        String figure = link("violations detected in " + count(d.detected()) + " of " + count(d.runs())
                + (d.runs() == 1 ? " run" : " runs") + " that reached a verdict");
        if (d.inconclusive().isEmpty()) {
            return figure;
        }
        return figure + "; " + count(d.inconclusive().size()) + " inconclusive" + reasons(d.inconclusive());
    }

    /** For example ": nemesis, seeds 1030, 1037; drain-timeout, seed 6108", or nothing when the list is empty. */
    private static String reasons(List<Totals.Inconclusive> inconclusive) {
        if (inconclusive.isEmpty()) {
            return "";
        }
        Map<String, List<Long>> seeds = new LinkedHashMap<>();
        inconclusive.forEach(i -> seeds.computeIfAbsent(i.reason(), r -> new ArrayList<>()).add(i.seed()));
        return ": " + seeds.entrySet().stream()
                .map(e -> e.getKey() + (e.getValue().size() == 1 ? ", seed " : ", seeds ")
                        + e.getValue().stream().map(String::valueOf).collect(Collectors.joining(", ")))
                .collect(Collectors.joining("; "));
    }

    /** One decimal below 10 ms, whole numbers from 10 ms up: the same rule as the results page. */
    private static String latency(double ms) {
        double tenths = Math.round(ms * 10) / 10.0;
        return tenths < 10 ? String.format(Locale.US, "%.1f", tenths) : count(Math.round(ms));
    }

    /** The newest benchmark; older ones stay in the results page data. */
    private static String bench(List<ResultFile> bench) {
        if (bench.isEmpty()) {
            return "not measured";
        }
        ResultFile b = bench.getLast();
        return "[" + count(b.number("sustainedTps")) + " per second, p99 " + latency(b.decimal("sustainedP99Ms"))
                + " ms](" + b.path() + ") on " + b.text("hardware") + "; Docker VM " + b.number("dockerVm", "cpus")
                + " CPUs, " + b.number("dockerVm", "memoryGiB") + " GiB; API pool " + b.number("apiPool");
    }

    private static String verdict(ResultFile run) {
        if (!Totals.hasVerdict(run)) {
            return Totals.NO_VERDICT;
        }
        return Totals.detected(run) ? "detected" : "not detected";
    }

    private static String runList(List<ResultFile> runs) {
        if (runs.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("\n<details>\n<summary>Raw output of each run</summary>\n\n");
        for (ResultFile run : runs) {
            out.append("- [").append(run.id()).append("](").append(run.path()).append("): ").append(run.text("outcome"));
            if (run.text("inconclusiveReason") != null) {
                out.append(" (").append(run.text("inconclusiveReason")).append(')');
            }
            if (run.text("mutation") != null) {
                out.append(", mutation ").append(run.text("mutation")).append(", ").append(verdict(run));
            }
            out.append('\n');
        }
        return out.append("\n</details>\n").toString();
    }
}
