package ledgerline.checker;

import java.util.Optional;
import javax.sql.DataSource;
import ledgerline.history.History;

/**
 * Inputs of a check. {@code history} may be null; invariants that need it then report
 * {@link Status#SKIPPED}. {@code ledger} must connect as a role that can read the ledger schema.
 */
public record CheckContext(DataSource ledger, Optional<DataSource> downstream, History history, RunInfo run) {

    public CheckContext {
        if (ledger == null || downstream == null || run == null) {
            throw new IllegalArgumentException("ledger, downstream and run are required");
        }
    }
}
