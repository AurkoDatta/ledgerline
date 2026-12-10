package ledgerline.harness.schedule;

import java.util.EnumSet;
import java.util.Set;

/** What a schedule may contain: the length of the fault window and the kinds allowed in it. */
public record ScheduleConfig(long faultWindowMs, Set<FaultKind> kinds) {

    public ScheduleConfig {
        if (faultWindowMs < 0) {
            throw new IllegalArgumentException("faultWindowMs must not be negative");
        }
        kinds = Set.copyOf(kinds);
    }

    /** Every kind. */
    public static ScheduleConfig defaults(long faultWindowMs) {
        return new ScheduleConfig(faultWindowMs, EnumSet.allOf(FaultKind.class));
    }
}
