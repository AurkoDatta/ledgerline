package ledgerline.checker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What I6 reads, one side per schema, held in memory so the two sides are never joined in SQL. */
final class I6Data {

    static final String CONSUMER = "ledgerline-downstream";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    record Transfer(String id, String debit, String credit, long amount, String currency, String reference) {}

    record OutboxEvent(UUID eventId, String transferId, JsonNode payload, boolean published) {}

    record Account(long balance, long entrySeq) {}

    record Activity(String account, long signedAmount) {}

    record Totals(long net, long eventCount) {}

    /** Ledger side. */
    record Ledger(Map<String, Transfer> transfers, List<OutboxEvent> outbox, Map<String, Account> accounts) {

        static Ledger read(Connection c) throws SQLException {
            Map<String, Transfer> transfers = new LinkedHashMap<>();
            query(c, "SELECT id::text, debit_account_id, credit_account_id, amount, currency::text, reference "
                    + "FROM ledger.transfer ORDER BY id", rs -> {
                String id = rs.getString(1);
                transfers.put(id, new Transfer(id, rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6)));
            });
            List<OutboxEvent> outbox = new ArrayList<>();
            query(c, "SELECT event_id, transfer_id::text, payload::text, published_at IS NOT NULL "
                    + "FROM ledger.outbox ORDER BY id", rs -> outbox.add(new OutboxEvent(
                    rs.getObject(1, UUID.class), rs.getString(2), MAPPER.readTree(rs.getString(3)),
                    rs.getBoolean(4))));
            Map<String, Account> accounts = new HashMap<>();
            query(c, "SELECT id, balance, entry_seq FROM ledger.account",
                    rs -> accounts.put(rs.getString(1), new Account(rs.getLong(2), rs.getLong(3))));
            return new Ledger(transfers, outbox, accounts);
        }
    }

    /** Downstream side. */
    record Downstream(Set<UUID> inboxForConsumer, Set<UUID> inboxAll, long inboxRows,
                      Map<UUID, List<Activity>> activity, Map<UUID, List<Long>> activityIds, long activityRows,
                      Map<String, Totals> totals,
                      List<Long> deadLetters) {

        static Downstream read(Connection c) throws SQLException {
            Set<UUID> forConsumer = new HashSet<>();
            Set<UUID> all = new HashSet<>();
            long[] rows = {0};
            query(c, "SELECT consumer, event_id FROM downstream.inbox", rs -> {
                rows[0]++;
                UUID event = rs.getObject(2, UUID.class);
                all.add(event);
                if (CONSUMER.equals(rs.getString(1))) {
                    forConsumer.add(event);
                }
            });
            Map<UUID, List<Activity>> activity = new HashMap<>();
            Map<UUID, List<Long>> activityIds = new HashMap<>();
            long[] activityRows = {0};
            query(c, "SELECT event_id, account_id, signed_amount, id FROM downstream.account_activity", rs -> {
                activityRows[0]++;
                UUID event = rs.getObject(1, UUID.class);
                activity.computeIfAbsent(event, k -> new ArrayList<>())
                        .add(new Activity(rs.getString(2), rs.getLong(3)));
                activityIds.computeIfAbsent(event, k -> new ArrayList<>()).add(rs.getLong(4));
            });
            Map<String, Totals> totals = new HashMap<>();
            query(c, "SELECT account_id, net, event_count FROM downstream.account_totals",
                    rs -> totals.put(rs.getString(1), new Totals(rs.getLong(2), rs.getLong(3))));
            List<Long> dead = new ArrayList<>();
            query(c, "SELECT id FROM downstream.dead_letter ORDER BY id", rs -> dead.add(rs.getLong(1)));
            return new Downstream(forConsumer, all, rows[0], activity, activityIds, activityRows[0], totals, dead);
        }
    }

    @FunctionalInterface
    private interface RowReader {
        void read(ResultSet rs) throws SQLException;
    }

    private static void query(Connection c, String sql, RowReader reader) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                reader.read(rs);
            }
        }
    }

    private I6Data() {}
}
