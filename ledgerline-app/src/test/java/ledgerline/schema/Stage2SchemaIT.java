package ledgerline.schema;

import static ledgerline.schema.LedgerFixture.postBalancedTransfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import ledgerline.support.LedgerlinePostgres;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** V2 and V3: outbox publish-once, append-only downstream and recon tables, and each role's grants. */
class Stage2SchemaIT extends PostgresIntegrationTest {

    private static final String PUBLISH_ONCE = "ledger.outbox allows only setting published_at once";
    private static final String PERMISSION_DENIED = "permission denied";
    private static final String APP = "ledgerline_app";
    private static final String RELAY = "ledgerline_relay";
    private static final String CONSUMER = "ledgerline_consumer";
    private static final String CHECKER = "ledgerline_checker";
    private static final String OWNER = "ledgerline_owner";

    @Nested
    class Outbox {

        @Test
        void relaySetsPublishedAtOnce() throws SQLException {
            long id = unpublishedOutboxRow();

            assertThat(execute(RELAY, "UPDATE ledger.outbox SET published_at = now() WHERE id = " + id)).isEqualTo(1);
            assertThat(query(CHECKER, "SELECT published_at IS NOT NULL FROM ledger.outbox WHERE id = " + id))
                    .isEqualTo("t");
        }

        @Test
        void aSecondPublishIsRejected() throws SQLException {
            long id = unpublishedOutboxRow();
            execute(RELAY, "UPDATE ledger.outbox SET published_at = now() WHERE id = " + id);

            assertRejected(RELAY, "UPDATE ledger.outbox SET published_at = now() WHERE id = " + id, PUBLISH_ONCE);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "UPDATE ledger.outbox SET published_at = NULL WHERE id = %d",
                "UPDATE ledger.outbox SET payload = '{\"x\":1}' WHERE id = %d",
                "UPDATE ledger.outbox SET published_at = now(), payload = '{\"x\":1}' WHERE id = %d",
                "UPDATE ledger.outbox SET published_at = now(), event_type = event_type, created_at = now() - interval '1 day' WHERE id = %d",
                "UPDATE ledger.outbox SET published_at = now(), event_id = gen_random_uuid() WHERE id = %d"})
        void anyOtherUpdateIsRejectedEvenFromTheOwner(String sql) throws SQLException {
            long id = unpublishedOutboxRow();

            assertRejected(OWNER, sql.formatted(id), PUBLISH_ONCE);
        }

        @Test
        void unpublishingAPublishedRowIsRejected() throws SQLException {
            long id = unpublishedOutboxRow();
            execute(RELAY, "UPDATE ledger.outbox SET published_at = now() WHERE id = " + id);

            assertRejected(OWNER, "UPDATE ledger.outbox SET published_at = NULL WHERE id = " + id, PUBLISH_ONCE);
        }

        @Test
        void deleteAndTruncateAreRejectedEvenFromTheOwner() throws SQLException {
            long id = unpublishedOutboxRow();

            assertRejected(OWNER, "DELETE FROM ledger.outbox WHERE id = " + id, "ledger.outbox is append-only");
            assertRejected(OWNER, "TRUNCATE ledger.outbox", "ledger.outbox is append-only");
        }

        @Test
        void aTransferHasAtMostOneOutboxRow() throws SQLException {
            UUID transferId;
            try (Connection app = LedgerlinePostgres.connect(APP)) {
                transferId = postBalancedTransfer(app, 10);
            }
            insertOutbox(transferId);

            assertThatThrownBy(() -> insertOutbox(transferId))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("outbox_transfer_id_key");
        }
    }

    @Nested
    class AppendOnly {

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "downstream.inbox            | UPDATE downstream.inbox SET topic = topic",
                "downstream.inbox            | DELETE FROM downstream.inbox",
                "downstream.inbox            | TRUNCATE downstream.inbox",
                "downstream.account_activity | UPDATE downstream.account_activity SET signed_amount = signed_amount",
                "downstream.account_activity | DELETE FROM downstream.account_activity",
                "downstream.account_activity | TRUNCATE downstream.account_activity",
                "downstream.dead_letter      | UPDATE downstream.dead_letter SET error = error",
                "downstream.dead_letter      | DELETE FROM downstream.dead_letter",
                "downstream.dead_letter      | TRUNCATE downstream.dead_letter",
                "ledger.recon_break          | UPDATE ledger.recon_break SET bank_ref = bank_ref",
                "ledger.recon_break          | DELETE FROM ledger.recon_break",
                "ledger.recon_break          | TRUNCATE ledger.recon_break",
                "ledger.recon_run            | UPDATE ledger.recon_run SET drift_amount = drift_amount",
                "ledger.recon_run            | DELETE FROM ledger.recon_run",
                "ledger.recon_run            | TRUNCATE ledger.recon_run CASCADE"})
        void rejectsChangesEvenFromTheOwner(String table, String sql) throws SQLException {
            downstreamRows();
            reconRows();

            assertRejected(OWNER, sql, table + " is append-only");
        }

        @Test
        void consumerUpdatesTheRunningTotals() throws SQLException {
            String account = "acct-" + UUID.randomUUID();
            execute(CONSUMER, "INSERT INTO downstream.account_totals VALUES ('%s', 10, 1)".formatted(account));

            assertThat(execute(CONSUMER, """
                    UPDATE downstream.account_totals SET net = net + 5, event_count = event_count + 1
                    WHERE account_id = '%s'""".formatted(account))).isEqualTo(1);
        }
    }

    @Nested
    class Grants {

        @Test
        void tableGrantsAreExactlyTheContract() throws SQLException {
            String readWrite = "INSERT,SELECT";
            Map<String, String> expected = new TreeMap<>();
            for (String table : new String[] {"account", "entry", "idempotency_key", "outbox", "recon_break",
                    "recon_run", "transfer"}) {
                expected.put(APP + " ledger." + table, readWrite);
                expected.put(CHECKER + " ledger." + table, "SELECT");
            }
            expected.put(RELAY + " ledger.outbox", "SELECT");
            for (String table : new String[] {"dead_letter", "inbox", "account_activity"}) {
                expected.put(CONSUMER + " downstream." + table, readWrite);
            }
            expected.put(CONSUMER + " downstream.account_totals", "INSERT,SELECT,UPDATE");
            for (String table : new String[] {"account_activity", "account_totals", "dead_letter", "inbox"}) {
                expected.put(CHECKER + " downstream." + table, "SELECT");
            }

            assertThat(grouped("""
                    SELECT grantee || ' ' || table_schema || '.' || table_name, privilege_type
                    FROM information_schema.role_table_grants
                    WHERE grantee IN ('ledgerline_app', 'ledgerline_relay', 'ledgerline_consumer', 'ledgerline_checker')
                      AND table_schema IN ('ledger', 'downstream')""")).isEqualTo(expected);
        }

        @Test
        void updateGrantsAreExactlyTheContract() throws SQLException {
            assertThat(grouped("""
                    SELECT grantee || ' ' || table_schema || '.' || table_name, column_name
                    FROM information_schema.column_privileges
                    WHERE privilege_type = 'UPDATE'
                      AND grantee IN ('ledgerline_app', 'ledgerline_relay', 'ledgerline_consumer', 'ledgerline_checker')
                      AND table_schema IN ('ledger', 'downstream')""")).isEqualTo(Map.of(
                    APP + " ledger.account", "balance,entry_seq",
                    RELAY + " ledger.outbox", "published_at",
                    CONSUMER + " downstream.account_totals", "account_id,event_count,net"));
        }

        @Test
        void schemaUsageIsExactlyTheContract() throws SQLException {
            assertThat(grouped("""
                    SELECT r.rolname, s.nspname
                    FROM pg_roles r CROSS JOIN pg_namespace s
                    WHERE r.rolname IN ('ledgerline_app', 'ledgerline_relay', 'ledgerline_consumer', 'ledgerline_checker')
                      AND s.nspname IN ('ledger', 'downstream')
                      AND has_schema_privilege(r.oid, s.oid, 'USAGE')""")).isEqualTo(Map.of(
                    APP, "ledger",
                    RELAY, "ledger",
                    CONSUMER, "downstream",
                    CHECKER, "downstream,ledger"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "SELECT count(*) FROM ledger.outbox",
                "SELECT count(*) FROM ledger.transfer",
                "SELECT count(*) FROM ledger.account"})
        void consumerCannotReadTheLedger(String sql) {
            assertRejected(CONSUMER, sql, PERMISSION_DENIED);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "SELECT count(*) FROM ledger.transfer",
                "UPDATE ledger.outbox SET payload = payload",
                "INSERT INTO ledger.outbox (transfer_id, event_type, payload) VALUES (gen_random_uuid(), 'TransferPosted', '{}')",
                "SELECT count(*) FROM downstream.inbox"})
        void relayOnlyReadsAndPublishesTheOutbox(String sql) {
            assertRejected(RELAY, sql, PERMISSION_DENIED);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "UPDATE ledger.outbox SET published_at = now()",
                "SELECT count(*) FROM downstream.inbox"})
        void appCannotPublishOrReadDownstream(String sql) {
            assertRejected(APP, sql, PERMISSION_DENIED);
        }

        @Test
        void checkerReadsDownstreamButCannotWrite() throws SQLException {
            downstreamRows();
            for (String table : new String[] {"inbox", "account_activity", "account_totals", "dead_letter"}) {
                assertThat(Long.parseLong(query(CHECKER, "SELECT count(*) FROM downstream." + table)))
                        .isNotNegative();
            }
            assertRejected(CHECKER, "INSERT INTO downstream.account_totals VALUES ('x', 0, 0)", PERMISSION_DENIED);
        }
    }

    private static long unpublishedOutboxRow() throws SQLException {
        UUID transferId;
        try (Connection app = LedgerlinePostgres.connect(APP)) {
            transferId = postBalancedTransfer(app, 10);
        }
        return insertOutbox(transferId);
    }

    private static long insertOutbox(UUID transferId) throws SQLException {
        try (Connection app = LedgerlinePostgres.connect(APP);
             PreparedStatement ps = app.prepareStatement("""
                     INSERT INTO ledger.outbox (transfer_id, event_type, payload)
                     VALUES (?, 'TransferPosted', '{}') RETURNING id""")) {
            ps.setObject(1, transferId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** One row in each append-only downstream table, written as the consumer. */
    private static void downstreamRows() throws SQLException {
        UUID event = UUID.randomUUID();
        execute(CONSUMER, """
                INSERT INTO downstream.inbox (consumer, event_id, topic, partition, kafka_offset)
                VALUES ('ledgerline-downstream', '%1$s', 'ledger.transfer-posted.v1', 0, 1);
                INSERT INTO downstream.account_activity (event_id, transfer_id, account_id, signed_amount, posted_at)
                VALUES ('%1$s', gen_random_uuid(), 'acct-1', -5, now());
                INSERT INTO downstream.dead_letter (topic, partition, kafka_offset, raw_value, error)
                VALUES ('ledger.transfer-posted.v1', 0, 2, '\\x00', 'bad record')""".formatted(event));
    }

    /** A run with one break, written as the app in one transaction. */
    private static void reconRows() throws SQLException {
        execute(APP, """
                WITH run AS (
                    INSERT INTO ledger.recon_run (value_date, file_sha256, row_count, matched_count, break_count,
                                                  drift_amount, started_at)
                    VALUES (current_date, sha256('f'), 1, 0, 1, 5, now()) RETURNING id)
                INSERT INTO ledger.recon_break (run_id, type, transfer_ref, bank_ref, ledger_amount, ledger_date)
                SELECT id, 'MISSING_IN_BANK', gen_random_uuid(), NULL, -5, current_date FROM run""");
    }

    private static void assertRejected(String role, String sql, String message) {
        assertThatThrownBy(() -> execute(role, sql))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining(message);
    }

    private static int execute(String role, String sql) throws SQLException {
        try (Connection c = LedgerlinePostgres.connect(role); Statement st = c.createStatement()) {
            st.execute(sql);
            return Math.max(st.getUpdateCount(), 0);
        }
    }

    private static String query(String role, String sql) throws SQLException {
        try (Connection c = LedgerlinePostgres.connect(role);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** Two-column result as key to sorted, comma-joined values, read as the superuser. */
    private static Map<String, String> grouped(String sql) throws SQLException {
        Map<String, Set<String>> sets = new TreeMap<>();
        try (Connection c = LedgerlinePostgres.connectAsSuperuser();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                sets.computeIfAbsent(rs.getString(1), k -> new TreeSet<>()).add(rs.getString(2));
            }
        }
        Map<String, String> joined = new TreeMap<>();
        sets.forEach((k, v) -> joined.put(k, String.join(",", v)));
        return joined;
    }
}
