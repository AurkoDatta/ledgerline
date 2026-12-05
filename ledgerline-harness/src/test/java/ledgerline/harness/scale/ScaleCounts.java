package ledgerline.harness.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/** Row counts that a loaded ledger of {@code operations} operations must have. */
final class ScaleCounts {

    private ScaleCounts() {
    }

    static void assertComplete(Connection c, long operations) throws SQLException {
        Map<String, Long> expected = Map.of(
                "ledger.transfer", operations,
                "ledger.entry", 2 * operations,
                "ledger.idempotency_key", operations,
                "ledger.outbox", operations,
                "downstream.inbox", operations,
                "downstream.account_activity", 2 * operations);
        for (Map.Entry<String, Long> table : expected.entrySet()) {
            assertThat(count(c, "SELECT count(*) FROM " + table.getKey())).as(table.getKey()).isEqualTo(table.getValue());
        }
        assertThat(count(c, "SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL")).isZero();
        assertThat(count(c, "SELECT count(*) FROM downstream.dead_letter")).isZero();
    }

    static long count(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
