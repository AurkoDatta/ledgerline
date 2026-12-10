package ledgerline.harness.report;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sums over the committed runs. Mutation runs break the system on purpose, so they are counted
 * only in the mutation figures and in nothing else.
 */
record Totals(
        long transfers, long passRuns, long failRuns, long inconclusiveRuns, long violations,
        Map<String, Long> faultsByKind, Map<String, Long> ops, Map<String, Long> keys,
        Map<String, Detection> mutations) {

    static final List<String> FAULT_KINDS = List.of(
            "KILL", "PAUSE", "LATENCY", "TIMEOUT", "RESET_PEER", "DOWN", "DUPLICATE_BURST", "REORDER_BURST");
    /** Optional mutation that is reported on its own and left out of the main mutation figure. */
    static final String OPTIONAL_MUTATION = "commit-offset-first";

    record Detection(long runs, long detected) {
        Detection plus(Detection other) {
            return new Detection(runs + other.runs, detected + other.detected);
        }
    }

    static Totals of(List<ResultFile> runs) {
        List<ResultFile> normal = runs.stream().filter(r -> r.text("mutation") == null).toList();
        return new Totals(
                normal.stream().filter(r -> outcome(r, "PASS")).mapToLong(r -> r.number("transfers")).sum(),
                normal.stream().filter(r -> outcome(r, "PASS")).count(),
                normal.stream().filter(r -> outcome(r, "FAIL")).count(),
                normal.stream().filter(r -> outcome(r, "INCONCLUSIVE")).count(),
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
                .reduce(new Detection(0, 0), Detection::plus);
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
                long detected = run.field("mutationDetected").asBoolean(false) ? 1 : 0;
                byKind.merge(mutation, new Detection(1, detected), Detection::plus);
            }
        }
        return byKind;
    }
}
