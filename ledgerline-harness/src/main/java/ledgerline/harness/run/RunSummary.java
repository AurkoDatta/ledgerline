package ledgerline.harness.run;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import ledgerline.checker.CheckReport;
import ledgerline.checker.CheckResult;
import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.history.EventType;
import ledgerline.history.History;
import ledgerline.history.HistoryEvent;
import tools.jackson.databind.JsonNode;

/** Builds summary.json, the one file the results report reads. */
final class RunSummary {

    private static final String I5_PREFIX = "I5";

    private RunSummary() {
    }

    /** The numbers a run produced, gathered by the run loop. */
    record Inputs(String runId, long seed, String gitCommit, String startedAt, long durationMs, RunOutcome outcome,
                  Optional<Mutation> mutation, Optional<CheckReport> report, Optional<History> history,
                  Map<FaultKind, Long> faults, long transfers, long checkerMs) {
    }

    static Map<String, Object> build(Inputs in) {
        Map<String, Object> summary = new TreeMap<>();
        summary.put("runId", in.runId());
        summary.put("seed", in.seed());
        summary.put("gitCommit", in.gitCommit());
        summary.put("startedAt", in.startedAt());
        summary.put("durationMs", in.durationMs());
        summary.put("outcome", in.outcome().outcome().name());
        summary.put("inconclusiveReason", in.outcome().inconclusiveReason());
        summary.put("mutation", in.mutation().map(Mutation::flag).orElse(null));
        summary.put("mutationDetected", RunOutcome.mutationDetected(in.mutation(), in.report()));
        Map<String, Object> faults = new TreeMap<>();
        for (FaultKind kind : FaultKind.values()) {
            faults.put(kind.name(), in.faults().getOrDefault(kind, 0L));
        }
        summary.put("faults", faults);
        summary.put("ops", ops(in.history()));
        summary.put("keys", keys(in.report()));
        summary.put("transfers", in.transfers());
        summary.put("violations", in.report().map(RunOutcome::violations).orElse(0L));
        summary.put("failedInvariants", in.report().map(RunSummary::failed).orElse(List.of()));
        summary.put("checkerMs", in.checkerMs());
        return summary;
    }

    /** Attempts by completion type; every invoke counts as invoked. */
    static Map<String, Object> ops(Optional<History> history) {
        Map<EventType, Long> counts = new EnumMap<>(EventType.class);
        history.ifPresent(h -> {
            for (HistoryEvent event : h.events()) {
                counts.merge(event.type(), 1L, Long::sum);
            }
        });
        Map<String, Object> ops = new TreeMap<>();
        ops.put("invoked", counts.getOrDefault(EventType.INVOKE, 0L));
        ops.put("ok", counts.getOrDefault(EventType.OK, 0L));
        ops.put("fail", counts.getOrDefault(EventType.FAIL, 0L));
        ops.put("info", counts.getOrDefault(EventType.INFO, 0L));
        return ops;
    }

    /** From I5's stats: keys left unsettled by the client and how the database settled them. */
    static Map<String, Object> keys(Optional<CheckReport> report) {
        Map<String, Long> stats = report.flatMap(r -> r.results().stream()
                        .filter(result -> result.invariantId().startsWith(I5_PREFIX))
                        .findFirst())
                .map(CheckResult::stats)
                .orElse(Map.of());
        Map<String, Object> keys = new TreeMap<>();
        keys.put("unsettled", stats.getOrDefault("unsettled", 0L));
        keys.put("applied", stats.getOrDefault("applied", 0L));
        keys.put("notApplied", stats.getOrDefault("not_applied", 0L));
        return keys;
    }

    /**
     * Applied faults by kind: start lines with no error, except bursts, which count by their end line
     * because a burst's error (the replayer failing) is reported there.
     */
    static Map<FaultKind, Long> appliedFaults(Path faultsJsonl) {
        Map<FaultKind, Long> counts = new EnumMap<>(FaultKind.class);
        try {
            for (String line : Files.readAllLines(faultsJsonl, StandardCharsets.UTF_8)) {
                JsonNode node = RunJson.JSON.readTree(line);
                FaultKind kind = FaultKind.valueOf(node.get("kind").asString());
                boolean burst = kind == FaultKind.DUPLICATE_BURST || kind == FaultKind.REORDER_BURST;
                String countedPhase = burst ? "end" : "start";
                if (countedPhase.equals(node.get("phase").asString()) && node.get("error").isNull()) {
                    counts.merge(kind, 1L, Long::sum);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + faultsJsonl, e);
        }
        return counts;
    }

    private static List<String> failed(CheckReport report) {
        return report.results().stream()
                .filter(result -> result.violations() > 0)
                .map(CheckResult::invariantId)
                .sorted()
                .toList();
    }
}
