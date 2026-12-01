package ledgerline.checker;

import java.util.List;
import java.util.Map;

/**
 * Result of one invariant. {@code examples} holds only real violations, a few per sub-check up to
 * ten in all. {@code stats} carries counts on every status, including one {@code violations.<sub-check>}
 * entry per sub-check that fired.
 */
public record CheckResult(
        String invariantId, Status status, long examined, long violations,
        List<Violation> examples, Map<String, Long> stats) {

    public CheckResult {
        examples = List.copyOf(examples);
        stats = Map.copyOf(stats);
    }

    public static CheckResult skipped(String invariantId) {
        return new CheckResult(invariantId, Status.SKIPPED, 0, 0, List.of(), Map.of());
    }

    public boolean hasViolation(String subCheck) {
        return stats.getOrDefault("violations." + subCheck, 0L) > 0;
    }
}
