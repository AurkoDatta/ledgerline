package ledgerline.harness.scale;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import ledgerline.history.EventType;
import ledgerline.history.HistoryEvent;
import ledgerline.history.HistoryWriter;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes a complete, consistent ledger of a given size straight into Postgres, as if a clean run had
 * posted it: accounts, transfers, entries with their running balances, idempotency keys, outbox
 * events, inbox rows, downstream effects and totals, plus the client history that matches them. The
 * first {@code accounts} operations mint into each account from {@code funding}; the rest move small
 * amounts between accounts, so no account that forbids overdraft ever goes negative.
 *
 * <p>With {@code fast} the load runs with triggers and foreign keys off, which only a superuser may
 * do. The same SQL runs with them on in a smaller test, which shows the database accepts the shape.
 */
final class BulkLoader {

    static final String FUNDING = "funding";
    static final String CONSUMER = "ledgerline-downstream";
    static final String TOPIC = "ledger.transfer-posted.v1";
    static final long MINT = 1_000_000_000L;
    private static final int FETCH = 10_000;
    private static final int PROCESSES = 64;
    private static final String TIMESTAMP = "to_char(p.posted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"')";

    private final int accounts;
    private final int transfers;

    BulkLoader(int accounts, int transfers) {
        if (accounts < 2 || transfers < 0) {
            throw new IllegalArgumentException("need at least two accounts and no negative transfer count");
        }
        this.accounts = accounts;
        this.transfers = transfers;
    }

    /** Operations in the history and transfers in the ledger: the mints plus the transfers. */
    long operations() {
        return (long) accounts + transfers;
    }

    void load(Connection c, boolean fast) throws SQLException {
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            if (fast) {
                st.execute("SET LOCAL session_replication_role = replica");
                st.execute("SET LOCAL synchronous_commit = off");
            }
            st.execute(plan());
            st.execute("INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES ('" + FUNDING + "', 'USD', true)");
            st.execute("INSERT INTO ledger.account (id, currency, allow_overdraft) "
                    + "SELECT 'acct-' || lpad(i::text, 4, '0'), 'USD', false FROM generate_series(1, " + accounts + ") i");
            st.execute("""
                    INSERT INTO ledger.transfer (id, idempotency_key, debit_account_id, credit_account_id, amount,
                                                 currency, reference, posted_at)
                    SELECT transfer_id, key, debit, credit, amount, 'USD', reference, posted_at
                    FROM scale_plan ORDER BY n""");
            st.execute("""
                    INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after)
                    SELECT transfer_id, account_id, direction, amount,
                           row_number() OVER w, sum(signed) OVER w
                    FROM (SELECT n, 0 AS side, transfer_id, debit AS account_id, 'D' AS direction, amount,
                                 -amount AS signed FROM scale_plan
                          UNION ALL
                          SELECT n, 1, transfer_id, credit, 'C', amount, amount FROM scale_plan) s
                    WINDOW w AS (PARTITION BY account_id ORDER BY n, side ROWS UNBOUNDED PRECEDING)
                    ORDER BY n, side""");
            st.execute("""
                    UPDATE ledger.account a SET balance = s.balance, entry_seq = s.entries
                    FROM (SELECT account_id, sum(CASE direction WHEN 'C' THEN amount ELSE -amount END) AS balance,
                                 count(*) AS entries
                          FROM ledger.entry GROUP BY account_id) s
                    WHERE a.id = s.account_id""");
            st.execute("""
                    INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body, transfer_id,
                                                        created_at)
                    SELECT p.key, sha256(convert_to(p.key, 'UTF8')), 201,
                           jsonb_build_object('transferId', p.transfer_id, 'idempotencyKey', p.key,
                                              'debitAccountId', p.debit, 'creditAccountId', p.credit,
                                              'amount', p.amount, 'currency', 'USD', 'reference', p.reference,
                                              'status', 'posted', 'postedAt', %s),
                           p.transfer_id, p.posted_at
                    FROM scale_plan p""".formatted(TIMESTAMP));
            st.execute("""
                    INSERT INTO ledger.outbox (event_id, transfer_id, event_type, payload, created_at, published_at)
                    SELECT p.event_id, p.transfer_id, 'TransferPosted',
                           jsonb_build_object('eventType', 'TransferPosted', 'version', 1,
                                              'transferId', p.transfer_id, 'debitAccountId', p.debit,
                                              'creditAccountId', p.credit, 'amount', p.amount, 'currency', 'USD',
                                              'reference', p.reference, 'postedAt', %s, 'eventId', p.event_id),
                           p.posted_at, p.posted_at + interval '50 milliseconds'
                    FROM scale_plan p ORDER BY p.n""".formatted(TIMESTAMP));
            st.execute("""
                    INSERT INTO downstream.inbox (consumer, event_id, topic, partition, kafka_offset, received_at)
                    SELECT '%s', event_id, '%s', (n %% 3)::int, n, posted_at + interval '100 milliseconds'
                    FROM scale_plan ORDER BY n""".formatted(CONSUMER, TOPIC));
            st.execute("""
                    INSERT INTO downstream.account_activity (event_id, transfer_id, account_id, signed_amount, posted_at)
                    SELECT event_id, transfer_id, account_id, signed, posted_at
                    FROM (SELECT n, 0 AS side, event_id, transfer_id, debit AS account_id, -amount AS signed, posted_at
                          FROM scale_plan
                          UNION ALL
                          SELECT n, 1, event_id, transfer_id, credit, amount, posted_at FROM scale_plan) s
                    ORDER BY n, side""");
            st.execute("""
                    INSERT INTO downstream.account_totals (account_id, net, event_count)
                    SELECT account_id, sum(signed_amount), count(*) FROM downstream.account_activity
                    GROUP BY account_id""");
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(autoCommit);
        }
        try (Statement st = c.createStatement()) {
            // Fresh tables have no statistics; without them the checker's plans would measure that, not the checker.
            st.execute("ANALYZE");
        }
    }

    /**
     * One row per operation: the plan every table and the history are written from. Ids are
     * generated here once, so each table and the history agree on them.
     */
    private String plan() {
        int a = accounts;
        return """
                CREATE TABLE scale_plan AS
                SELECT n, mint,
                       CASE WHEN mint THEN '%1$s' ELSE 'acct-' || lpad((d + 1)::text, 4, '0') END AS debit,
                       CASE WHEN mint THEN 'acct-' || lpad(n::text, 4, '0')
                            ELSE 'acct-' || lpad(((d + 1 + n %% (%2$d - 1)) %% %2$d + 1)::text, 4, '0') END AS credit,
                       CASE WHEN mint THEN %3$d ELSE (n * 104729) %% 1000 + 1 END::bigint AS amount,
                       CASE WHEN NOT mint AND n %% 10 = 0 THEN 'inv-' || n END AS reference,
                       'scale-' || lpad(n::text, 8, '0') AS key,
                       uuidv7() AS transfer_id,
                       uuidv7() AS event_id,
                       timestamptz '2026-12-01 00:00:00+00' + n * interval '1 millisecond' AS posted_at
                FROM (SELECT n, n <= %2$d AS mint, (n * 7919) %% %2$d AS d
                      FROM generate_series(1::bigint, %4$d) n) g""".formatted(FUNDING, a, MINT, a + transfers);
    }

    /** The client history of the same operations: one invoke and one ok per operation, in plan order. */
    void writeHistory(Connection c, Path file) throws SQLException, IOException {
        JsonMapper json = JsonMapper.builder().build();
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        long t = 0;
        try (HistoryWriter out = HistoryWriter.open(file);
             PreparedStatement ps = c.prepareStatement(
                     "SELECT n, mint, key, debit, credit, amount, reference, transfer_id::text FROM scale_plan ORDER BY n")) {
            ps.setFetchSize(FETCH);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long n = rs.getLong(1);
                    String f = rs.getBoolean(2) ? "mint" : "transfer";
                    String key = rs.getString(3);
                    int process = 1 + (int) (n % PROCESSES);
                    ObjectNode request = json.createObjectNode()
                            .put("debit", rs.getString(4)).put("credit", rs.getString(5))
                            .put("amount", rs.getLong(6)).put("currency", "USD");
                    String reference = rs.getString(7);
                    if (reference != null) {
                        request.put("reference", reference);
                    }
                    ObjectNode ok = json.createObjectNode().put("transferId", rs.getString(8)).put("replayed", false);
                    out.append(HistoryEvent.invoke(t++, process, f, key, request));
                    out.append(HistoryEvent.complete(t++, process, EventType.OK, f, key, ok, null, 201));
                }
            }
        } finally {
            c.rollback();
            c.setAutoCommit(autoCommit);
        }
    }
}
