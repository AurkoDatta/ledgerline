package ledgerline.checker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** The small per-account rows I6 holds in memory, and the downstream reads that are not streamed. */
final class I6Data {

    static final String CONSUMER = "ledgerline-downstream";

    record Account(long balance, long entrySeq) {}

    record Activity(String account, long signedAmount) {}

    record Totals(long net, long eventCount) {}

    private I6Data() {}

    /** One row per account; small whatever the run's size. */
    static Map<String, Totals> totals(Connection downstream) throws SQLException {
        Map<String, Totals> totals = new HashMap<>();
        try (PreparedStatement ps = downstream.prepareStatement(
                "SELECT account_id, net, event_count FROM downstream.account_totals");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                totals.put(rs.getString(1), new Totals(rs.getLong(2), rs.getLong(3)));
            }
        }
        return totals;
    }

    /** Records every dead letter as a violation, streaming, and returns how many there were. */
    static long deadLetters(Connection downstream, Findings findings) throws SQLException {
        long count = 0;
        try (PreparedStatement ps = downstream.prepareStatement("SELECT id FROM downstream.dead_letter ORDER BY id")) {
            ps.setFetchSize(Db.FETCH);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    count++;
                    findings.add("I6.dead-letter", Long.toString(rs.getLong(1)));
                }
            }
        }
        return count;
    }
}
