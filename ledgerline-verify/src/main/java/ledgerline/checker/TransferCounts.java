package ledgerline.checker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** Number of transfers stored under each idempotency key. */
final class TransferCounts {

    private TransferCounts() {}

    static Map<String, Integer> byKey(Connection c) throws SQLException {
        Map<String, Integer> counts = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT idempotency_key, count(*) FROM ledger.transfer GROUP BY idempotency_key")) {
            ps.setFetchSize(Db.FETCH);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    counts.put(rs.getString(1), rs.getInt(2));
                }
            }
        }
        return counts;
    }
}
