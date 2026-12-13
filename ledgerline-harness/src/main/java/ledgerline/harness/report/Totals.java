package ledgerline.harness.report;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/**
 * Sums over the committed runs. Mutation runs break the system on purpose, so they are counted
 * only in the mutation figures and in nothing else. A run without a verdict is never a pass or a
 * miss: it is listed on its own with its reason and seed.
 */
record Totals(
        long transfers, long passRuns, long failRuns, List<Inconclusive> inconclusive, long violations,
        Map<String, Long> faultsByKind, Map<String, Long> ops, Map<String, Long> keys,
        Map<String, Detection> mutations) {

    static final List<String> FAULT_KINDS = List.of(
            "KILL", "PAUSE", "LATENCY", "TIMEOUT", "RESET_PEER", "DOWN", "DUPLICATE_BURST", "REORDER_BURST");
    /** Optional mutation that is reported on its own and left out of the main mutation figure. */
    static final String OPTIONAL_MUTATION = "commit-offset-first";

    /** Reason given to a mutation run that is not INCONCLUSIVE but still has no verdict. */
    static final String NO_VERDICT = "no verdict";

    /** A run without a verdict: its reason, seed and id. */
    record Inconclusive(String reason, long seed, String runId) {
        static Inconclusive of(ResultFile run) {
            String reason = run.text("inconclusiveReason");
            return new Inconclusive(reason == null ? NO_VERDICT : reason, run.number("seed"), run.id());
        }
    }

    /** {@code runs} counts only the runs with a verdict; the others are in {@code inconclusive}. */
    record Detection(long runs, long detected, List<Inconclusive> inconclusive) {
        static final Detection NONE = new Detection(0, 0, List.of());

        Detection plus(Detection other) {
            return new Detection(runs + other.runs, detected + other.detected,
                    Stream.concat(inconclusive.stream(), other.inconclusive.stream()).toList());
        }
    }

    long inconclusiveRuns() {
        return inconclusive.size();
    }

    static Totals of(List<ResultFile> runs) {
        List<ResultFile> normal = runs.stream().filter(r -> r.text("mutation") == null).toList();
        return new Totals(
                normal.stream().filter(r -> outcome(r, "PASS")).mapToLong(r -> r.number("transfers")).sum(),
                normal.stream().filter(r -> outcome(r, "PASS")).count(),
                normal.stream().filter(r -> outcome(r, "FAIL")).count(),
                normal.stream().filter(r -> outcome(r, "INCONCLUSIVE")).map(Inconclusive::of).toList(),
                normal.stream().mapToLong(r -> r.number("violations")).sum(),
                sum(normal, "faults", FAULT_KINDS),
                sum(normal, "ops", List.of("invoked", "ok", "fail", "info")),
                sum(normal, "keys", List.of("unsettled", "applied", "notApplied")),
                mutations(runs));
    }

    /** The mutation figure over every kind except the optional one. */
    Detection requiredMutations() {
        return mutations.entrySet().stream()
                .filter(e -> !e.getKey().equals(OPTIONAL_MUTATION))
                .map(Map.Entry::getValue)
                .reduce(Detection.NONE, Detection::plus);
    }

    private static boolean outcome(ResultFile run, String outcome) {
        return outcome.equals(run.text("outcome"));
    }

    private static Map<String, Long> sum(List<ResultFile> runs, String group, List<String> names) {
        Map<String, Long> totals = new LinkedHashMap<>();
        for (String name : names) {
            totals.put(name, runs.stream().mapToLong(r -> r.number(group, name)).sum());
        }
        return totals;
    }

    private static Map<String, Detection> mutations(List<ResultFile> runs) {
        Map<String, Detection> byKind = new LinkedHashMap<>();
        for (ResultFile run : runs) {
            String mutation = run.text("mutation");
            if (mutation != null) {
                byKind.merge(mutation, detection(run), Detection::plus);
            }
        }
        return byKind;
    }

    /** Inconclusive, or with mutationDetected null, means no verdict: neither caught nor missed. */
    private static Detection detection(ResultFile run) {
        if (!hasVerdict(run)) {
            return new Detection(0, 0, List.of(Inconclusive.of(run)));
        }
        return new Detection(1, detected(run) ? 1 : 0, List.of());
    }

    static boolean hasVerdict(ResultFile run) {
        return !outcome(run, "INCONCLUSIVE") && !mutationDetected(run).isNull();
    }

    static boolean detected(ResultFile run) {
        return mutationDetected(run).asBoolean();
    }

    /** true, false or null; anything else fails by file name rather than counting as a miss. */
    private static JsonNode mutationDetected(ResultFile run) {
        JsonNode node = run.field("mutationDetected");
        if (!node.isBoolean() && !node.isNull()) {
            throw new IllegalStateException(run.path() + " field mutationDetected is not true, false or null");
        }
        return node;
    }
}
