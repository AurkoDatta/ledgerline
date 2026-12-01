package ledgerline.mutation;

import java.util.ArrayList;
import java.util.List;

/**
 * Test-only switches that break a guarantee on purpose, so the checker can prove it notices.
 * They bind only under the {@code mutation} profile and are all off by default.
 */
public record MutationSwitches(boolean skipIdempotency, boolean skipInbox, boolean commitOffsetFirst) {

    public static final MutationSwitches NONE = new MutationSwitches(false, false, false);

    /** Active switches by property name, for the startup warning and /actuator/info. */
    public List<String> active() {
        List<String> names = new ArrayList<>();
        if (skipIdempotency) {
            names.add("skip-idempotency");
        }
        if (skipInbox) {
            names.add("skip-inbox");
        }
        if (commitOffsetFirst) {
            names.add("commit-offset-first");
        }
        return List.copyOf(names);
    }
}
