package ledgerline.checker;

import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** All results of one check run. */
public record CheckReport(List<CheckResult> results) {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    public CheckReport {
        results = List.copyOf(results);
    }

    /** True only when every result is PASS. A skipped invariant is not a pass. */
    public boolean passed() {
        return results.stream().allMatch(r -> r.status() == Status.PASS);
    }

    public CheckResult result(String invariantId) {
        return results.stream()
                .filter(r -> r.invariantId().equals(invariantId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no result for " + invariantId));
    }

    /** The JSON written to {@code check.json}. */
    public String toJson() {
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this);
    }
}
