package ledgerline.schema;

import static ledgerline.schema.LedgerFixture.createAccount;
import static ledgerline.schema.LedgerFixture.insertEntry;
import static ledgerline.schema.LedgerFixture.insertIdempotencyKey;
import static ledgerline.schema.LedgerFixture.insertTransfer;
import static ledgerline.schema.LedgerFixture.postBalancedTransfer;
import static ledgerline.schema.LedgerFixture.uniqueId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import ledgerline.support.LedgerlinePostgres;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LedgerSchemaIT extends PostgresIntegrationTest {

    private static final String UNBALANCED = "is not balanced";

    @Test
    void appRoleCommitsABalancedTransfer() throws SQLException {
        try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
            UUID transferId = postBalancedTransfer(app, 500);

            assertThat(count(app, "SELECT count(*) FROM ledger.entry WHERE transfer_id = '" + transferId + "'"))
                    .isEqualTo(2);
        }
    }

    @Nested
    class AppendOnly {

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "transfer        | UPDATE ledger.transfer SET amount = amount WHERE id = '%s'",
                "entry           | UPDATE ledger.entry SET amount = amount WHERE transfer_id = '%s'",
                "idempotency_key | UPDATE ledger.idempotency_key SET response_status = response_status WHERE transfer_id = '%s'",
                "entry           | DELETE FROM ledger.entry WHERE transfer_id = '%s'",
                "idempotency_key | DELETE FROM ledger.idempotency_key WHERE transfer_id = '%s'",
                "transfer        | DELETE FROM ledger.transfer WHERE id = '%s'"})
        void rejectsRowChangesEvenFromTheOwner(String table, String sql) throws SQLException {
            UUID transferId;
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                transferId = postBalancedTransfer(app, 100);
            }
            try (Connection owner = LedgerlinePostgres.connect("ledgerline_owner");
                 Statement st = owner.createStatement()) {
                assertThatThrownBy(() -> st.executeUpdate(sql.formatted(transferId)))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining(appendOnly(table));
            }
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "entry           | TRUNCATE ledger.entry",
                "idempotency_key | TRUNCATE ledger.idempotency_key",
                "transfer        | TRUNCATE ledger.transfer CASCADE"})
        void rejectsTruncateEvenFromTheOwner(String table, String sql) throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                postBalancedTransfer(app, 100);
            }
            try (Connection owner = LedgerlinePostgres.connect("ledgerline_owner");
                 Statement st = owner.createStatement()) {
                assertThatThrownBy(() -> st.execute(sql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining(appendOnly(table));
            }
        }
    }

    @Nested
    class TransferBalanced {

        @Test
        void rejectsATransferWithNoEntriesAtCommit() throws SQLException {
            assertCommitRejected((c, t) -> { });
        }

        @Test
        void rejectsATransferWithOnlyADebitAtCommit() throws SQLException {
            assertCommitRejected((c, t) -> insertEntry(c, t.id, t.debit, 'D', t.amount));
        }

        @Test
        void rejectsEntriesWhoseAmountDiffersFromTheTransfer() throws SQLException {
            assertCommitRejected((c, t) -> {
                insertEntry(c, t.id, t.debit, 'D', t.amount);
                insertEntry(c, t.id, t.credit, 'C', t.amount + 1);
            });
        }

        @Test
        void rejectsAnEntryOnTheWrongAccount() throws SQLException {
            assertCommitRejected((c, t) -> {
                String other = uniqueId("other");
                createAccount(c, other, "USD", false);
                insertEntry(c, t.id, t.debit, 'D', t.amount);
                insertEntry(c, t.id, other, 'C', t.amount);
            });
        }

        @Test
        void rejectsDirectionsSwappedBetweenTheAccounts() throws SQLException {
            assertCommitRejected((c, t) -> {
                insertEntry(c, t.id, t.credit, 'D', t.amount);
                insertEntry(c, t.id, t.debit, 'C', t.amount);
            });
        }

        @Test
        void rejectsAccountsInAnotherCurrency() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                app.setAutoCommit(false);
                String debit = uniqueId("funding");
                String credit = uniqueId("acct");
                createAccount(app, debit, "EUR", true);
                createAccount(app, credit, "EUR", false);
                String key = uniqueId("k");
                UUID id = insertTransfer(app, key, debit, credit, 10, "USD");
                insertEntry(app, id, debit, 'D', 10);
                insertEntry(app, id, credit, 'C', 10);
                insertIdempotencyKey(app, key, id);

                assertThatThrownBy(app::commit).isInstanceOf(SQLException.class).hasMessageContaining(UNBALANCED);
            }
        }

        private void assertCommitRejected(EntryWriter writer) throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                app.setAutoCommit(false);
                PendingTransfer t = PendingTransfer.open(app, 250);
                writer.write(app, t);

                assertThatThrownBy(app::commit).isInstanceOf(SQLException.class).hasMessageContaining(UNBALANCED);
            }
        }
    }

    @Nested
    class Constraints {

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "account_id_check                     | INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES ('bad id', 'USD', false)",
                "account_currency_check               | INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES ('%1$s-x', 'usd', false)",
                "transfer_amount_check                | INSERT INTO ledger.transfer (idempotency_key, debit_account_id, credit_account_id, amount, currency) VALUES ('k', '%1$s-d', '%1$s-c', 0, 'USD')",
                "transfer_amount_check                | INSERT INTO ledger.transfer (idempotency_key, debit_account_id, credit_account_id, amount, currency) VALUES ('k', '%1$s-d', '%1$s-c', 1000000000000001, 'USD')",
                "transfer_reference_check             | INSERT INTO ledger.transfer (idempotency_key, debit_account_id, credit_account_id, amount, currency, reference) VALUES ('k', '%1$s-d', '%1$s-c', 1, 'USD', repeat('r', 65))",
                "transfer_distinct_accounts           | INSERT INTO ledger.transfer (idempotency_key, debit_account_id, credit_account_id, amount, currency) VALUES ('k', '%1$s-d', '%1$s-d', 1, 'USD')",
                "idempotency_key_key_check            | INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body) VALUES ('bad key', sha256('x'), 422, '{}')",
                "idempotency_key_request_hash_check   | INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body) VALUES ('%1$s', '\\x00', 422, '{}')",
                "idempotency_outcome                  | INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body) VALUES ('%1$s', sha256('x'), 201, '{}')",
                "account_no_overdraft                 | UPDATE ledger.account SET balance = -1 WHERE id = '%1$s-c'"})
        void rejectsRowsThatBreakAConstraint(String constraint, String sql) throws SQLException {
            String prefix = uniqueId("c");
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app");
                 Statement st = app.createStatement()) {
                createAccount(app, prefix + "-d", "USD", true);
                createAccount(app, prefix + "-c", "USD", false);

                assertThatThrownBy(() -> st.executeUpdate(sql.formatted(prefix)))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining(constraint);
            }
        }

        @Test
        void rejectsAPostedKeyRowWithoutATransferAndARejectionWithOne() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                UUID transferId = postBalancedTransfer(app, 10);
                app.setAutoCommit(true);
                try (Statement st = app.createStatement()) {
                    assertThatThrownBy(() -> st.executeUpdate("""
                            INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body, transfer_id)
                            VALUES ('%s', sha256('x'), 422, '{}', '%s')""".formatted(uniqueId("k"), transferId)))
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("idempotency_outcome");
                }
            }
        }

        @Test
        void rejectsASecondEntryOnTheSameSideOfATransfer() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                app.setAutoCommit(false);
                PendingTransfer t = PendingTransfer.open(app, 5);
                insertEntry(app, t.id, t.debit, 'D', 5);

                assertThatThrownBy(() -> insertEntry(app, t.id, t.credit, 'D', 5))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("entry_one_per_side");
                app.rollback();
            }
        }

        @Test
        void rejectsTwoEntriesClaimingTheSamePositionOnAnAccount() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                app.setAutoCommit(false);
                PendingTransfer t = PendingTransfer.open(app, 5);
                try (Statement st = app.createStatement()) {
                    String insert = """
                            INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after)
                            VALUES ('%s', '%s', '%s', 5, 1, 0)""";
                    st.executeUpdate(insert.formatted(t.id, t.debit, "D"));

                    assertThatThrownBy(() -> st.executeUpdate(insert.formatted(t.id, t.debit, "C")))
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("entry_account_seq_unique");
                }
                app.rollback();
            }
        }
    }

    @Nested
    class Grants {

        @Test
        void appRoleCannotChangeAnAccountsCurrency() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app");
                 Statement st = app.createStatement()) {
                assertThatThrownBy(() -> st.executeUpdate("UPDATE ledger.account SET currency = 'EUR'"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("permission denied");
            }
        }

        @Test
        void checkerRoleReadsButCannotWrite() throws SQLException {
            try (Connection checker = LedgerlinePostgres.connect("ledgerline_checker");
                 Statement st = checker.createStatement()) {
                for (String table : new String[] {"account", "transfer", "entry", "idempotency_key"}) {
                    assertThat(count(checker, "SELECT count(*) FROM ledger." + table)).isNotNegative();
                }
                assertThatThrownBy(() -> st.executeUpdate(
                        "INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES ('x', 'USD', true)"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("permission denied");
            }
        }
    }

    @Nested
    class RoleTimeouts {

        @Test
        void appRoleGetsItsTimeouts() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app")) {
                assertThat(show(app, "lock_timeout")).isEqualTo("2s");
                assertThat(show(app, "statement_timeout")).isEqualTo("5s");
                assertThat(show(app, "transaction_timeout")).isEqualTo("6s");
                assertThat(show(app, "idle_in_transaction_session_timeout")).isEqualTo("10s");
            }
        }

        @Test
        void relayAndConsumerRolesGetTheirTransactionTimeouts() throws SQLException {
            try (Connection relay = LedgerlinePostgres.connect("ledgerline_relay");
                 Connection consumer = LedgerlinePostgres.connect("ledgerline_consumer")) {
                assertThat(show(relay, "transaction_timeout")).isEqualTo("30s");
                assertThat(show(consumer, "transaction_timeout")).isEqualTo("20s");
            }
        }

        @Test
        void transactionTimeoutEndsALongTransaction() throws SQLException {
            try (Connection app = LedgerlinePostgres.connect("ledgerline_app");
                 Statement st = app.createStatement()) {
                st.execute("SET statement_timeout = 0");
                st.execute("SET transaction_timeout = '300ms'");
                app.setAutoCommit(false);

                assertThatThrownBy(() -> st.execute("SELECT pg_sleep(2)"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("transaction timeout");
            }
        }
    }

    @FunctionalInterface
    private interface EntryWriter {
        void write(Connection c, PendingTransfer t) throws SQLException;
    }

    /**
     * A transfer row and its key row, with accounts, but no entries yet. Both accounts allow
     * overdraft so a broken entry can never trip the overdraft check before the commit does.
     */
    private record PendingTransfer(UUID id, String debit, String credit, long amount) {

        static PendingTransfer open(Connection c, long amount) throws SQLException {
            String debit = uniqueId("funding");
            String credit = uniqueId("acct");
            String key = uniqueId("k");
            createAccount(c, debit, "USD", true);
            createAccount(c, credit, "USD", true);
            UUID id = insertTransfer(c, key, debit, credit, amount, "USD");
            insertIdempotencyKey(c, key, id);
            return new PendingTransfer(id, debit, credit, amount);
        }
    }

    private static String appendOnly(String table) {
        return "ledger." + table + " is append-only";
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String show(Connection c, String setting) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SHOW " + setting)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
