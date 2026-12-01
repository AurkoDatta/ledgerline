package ledgerline.checker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Collects the violations of one invariant and builds its result. */
final class Findings {

    static final int MAX_EXAMPLES = 10;

    private final String invariantId;
    private final Map<String, Long> counts = new LinkedHashMap<>();
    private final Map<String, List<Violation>> examples = new LinkedHashMap<>();
    private final Map<String, Long> stats = new LinkedHashMap<>();

    Findings(String invariantId) {
        this.invariantId = invariantId;
    }

    void add(String subCheck, String subject) {
        counts.merge(subCheck, 1L, Long::sum);
        List<Violation> list = examples.computeIfAbsent(subCheck, k -> new ArrayList<>());
        if (list.size() < MAX_EXAMPLES) {
            list.add(new Violation(subCheck, subject));
        }
    }

    void stat(String name, long value) {
        stats.put(name, value);
    }

    CheckResult build(long examined) {
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        Map<String, Long> allStats = new LinkedHashMap<>(stats);
        counts.forEach((sub, n) -> allStats.put("violations." + sub, n));
        return new CheckResult(
                invariantId, total == 0 ? Status.PASS : Status.FAIL, examined, total, spread(), allStats);
    }

    /** Takes examples round-robin across sub-checks so one noisy sub-check cannot hide another. */
    private List<Violation> spread() {
        List<Violation> result = new ArrayList<>();
        for (int round = 0; result.size() < MAX_EXAMPLES; round++) {
            boolean any = false;
            for (List<Violation> list : examples.values()) {
                if (round < list.size() && result.size() < MAX_EXAMPLES) {
                    result.add(list.get(round));
                    any = true;
                }
            }
            if (!any) {
                break;
            }
        }
        return result;
    }
}
