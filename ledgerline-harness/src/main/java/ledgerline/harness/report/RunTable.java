package ledgerline.harness.report;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * The table the harness prints at the end of a campaign: one line per run from its summary.json, then
 * the totals in the same words and figures as the README block. Mutation runs appear only in the
 * mutation rows, never in the run, transfer and violation totals.
 */
public final class RunTable {

    private static final String ROW = "%-20s  %-12s  %12s  %10s  %s%n";

    private RunTable() {}

    /** Reads each run's summary.json; a missing or malformed summary fails naming the file. */
    public static String render(List<Path> runDirs) {
        List<ResultFile> runs = runDirs.stream()
                .map(dir -> ResultFile.read(dir.getParent(), dir.resolve("summary.json")))
                .toList();
        Totals totals = Totals.of(runs);
        StringBuilder out = new StringBuilder();
        out.append(String.format(Locale.US, ROW, "seed", "outcome", "transfers", "violations", "inconclusive reason"));
        for (ResultFile run : runs) {
            String reason = run.text("inconclusiveReason");
            out.append(String.format(Locale.US, ROW, run.number("seed"), run.text("outcome"),
                    ReadmeBlock.count(run.number("transfers")), ReadmeBlock.count(run.number("violations")),
                    reason == null ? "-" : ReadmeBlock.label(reason)));
        }
        out.append('\n');
        // Mutation runs break the system on purpose and count only in the mutation rows, as in the README.
        if (runs.stream().anyMatch(run -> run.text("mutation") == null)) {
            headline(out, totals);
        }
        Totals.Detection required = totals.requiredMutations();
        if (required.runs() > 0 || !required.inconclusive().isEmpty()) {
            line(out, "Mutation runs", ReadmeBlock.detectionText(required));
        }
        Totals.Detection optional = totals.mutations().get(Totals.OPTIONAL_MUTATION);
        if (optional != null) {
            line(out, "Mutation runs, " + Totals.OPTIONAL_MUTATION, ReadmeBlock.detectionText(optional));
        }
        return out.toString();
    }

    /** A reason code with the results page's words next to it; the code is what run files hold. */
    public static String codeAndLabel(String reason) {
        return reason + ": " + ReadmeBlock.label(reason);
    }

    private static void headline(StringBuilder out, Totals totals) {
        line(out, "Runs (PASS / FAIL / INCONCLUSIVE)", ReadmeBlock.count(totals.passRuns()) + " / "
                + ReadmeBlock.count(totals.failRuns()) + " / " + ReadmeBlock.count(totals.inconclusiveRuns())
                + (totals.inconclusive().isEmpty() ? "" : "; inconclusive" + ReadmeBlock.reasons(totals.inconclusive())));
        line(out, "Transfers across PASS runs", ReadmeBlock.count(totals.transfers()));
        line(out, "Invariant violations", ReadmeBlock.count(totals.violations()));
    }

    private static void line(StringBuilder out, String measure, String result) {
        out.append(measure).append(": ").append(result).append('\n');
    }
}
