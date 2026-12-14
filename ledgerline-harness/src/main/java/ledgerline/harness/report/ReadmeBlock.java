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

    private static final int SEEDS_PER_REASON = 3;
    /** The same labels as REASONS in docs/app.js. */
    private static final Map<String, String> REASONS = Map.of(
            "setup", "setup failed",
            "nemesis", "fault not applied",
            "drain-timeout", "drain timeout",
            "history-truncated", "history truncated",
            "harness-error", "harness error");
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

    /** The results page's words for a reason code, or the code itself if it has none. */
    static String label(String reason) {
        return REASONS.getOrDefault(reason, reason);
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
        Totals.Detection required = totals.requiredMutations();
        row(out, "Mutation runs", required.runs() == 0 && required.inconclusive().isEmpty()
                ? link(totals.mutations().isEmpty() ? "no mutation runs yet"
                        : "no runs with idempotency or inbox dedupe switched off yet")
                : detection(required));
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

    static String count(long value) {
        return String.format(Locale.US, "%,d", value);
    }

    /** Runs without a verdict stay outside "X of Y" and follow it with their reasons and seeds. */
    private static String detection(Totals.Detection d) {
        return link(detectionFigure(d)) + detectionRest(d);
    }

    /** The same words without the link, for the table the harness prints. */
    static String detectionText(Totals.Detection d) {
        return detectionFigure(d) + detectionRest(d);
    }

    private static String detectionFigure(Totals.Detection d) {
        if (d.runs() == 0) {
            return "no run reached a verdict";
        }
        return "violations detected in " + count(d.detected()) + " of " + count(d.runs())
                + (d.runs() == 1 ? " run" : " runs") + " that reached a verdict";
    }

    private static String detectionRest(Totals.Detection d) {
        return d.inconclusive().isEmpty() ? "" : "; " + notCounted(d.inconclusive());
    }

    /** The results page's words: "2 inconclusive (drain timeout), seeds 6108, 6112; 1 (setup failed), seed 9". */
    private static String notCounted(List<Totals.Inconclusive> inconclusive) {
        Map<String, List<Long>> seeds = new LinkedHashMap<>();
        inconclusive.forEach(i -> seeds
                .computeIfAbsent(label(i.reason()), r -> new ArrayList<>())
                .add(i.seed()));
        List<String> groups = new ArrayList<>();
        seeds.forEach((reason, list) -> {
            int rest = list.size() - SEEDS_PER_REASON;
            groups.add(count(list.size()) + (groups.isEmpty() ? " inconclusive" : "") + " (" + reason + "), "
                    + (list.size() == 1 ? "seed " : "seeds ")
                    + list.stream().limit(SEEDS_PER_REASON).map(String::valueOf).collect(Collectors.joining(", "))
                    + (rest > 0 ? " and " + count(rest) + " more" : ""));
        });
        return String.join("; ", groups);
    }

    /** For example ": fault not applied, seeds 1030, 1037; drain timeout, seed 6108", or nothing when the list is empty. */
    static String reasons(List<Totals.Inconclusive> inconclusive) {
        if (inconclusive.isEmpty()) {
            return "";
        }
        Map<String, List<Long>> seeds = new LinkedHashMap<>();
        inconclusive.forEach(i -> seeds.computeIfAbsent(i.reason(), r -> new ArrayList<>()).add(i.seed()));
        return ": " + seeds.entrySet().stream()
                .map(e -> label(e.getKey()) + (e.getValue().size() == 1 ? ", seed " : ", seeds ")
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
                out.append(" (").append(label(run.text("inconclusiveReason"))).append(')');
            }
            if (run.text("mutation") != null) {
                out.append(", mutation ").append(run.text("mutation")).append(", ").append(verdict(run));
            }
            out.append('\n');
        }
        return out.append("\n</details>\n").toString();
    }
}
