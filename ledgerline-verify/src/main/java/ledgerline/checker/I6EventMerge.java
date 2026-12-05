package ledgerline.checker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import ledgerline.checker.I6Data.Activity;

/**
 * Compares the outbox with the downstream inbox and effects as three streams, each sorted by event
 * id, in one pass. Memory is one event's rows at a time.
 */
final class I6EventMerge {

    /** Postgres sorts uuid as 16 unsigned bytes; {@link UUID#compareTo} compares signed longs. */
    static final Comparator<UUID> POSTGRES_ORDER = (a, b) -> {
        int high = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return high != 0 ? high : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    };

    private static final int EFFECTS_PER_EVENT = 2;
    private static final String EVENTS = """
            SELECT o.event_id, t.debit_account_id, t.credit_account_id, t.amount
            FROM ledger.outbox o LEFT JOIN ledger.transfer t ON t.id = o.transfer_id
            ORDER BY o.event_id
            """;
    private static final String INBOX = """
            SELECT event_id, bool_or(consumer = ?), count(*)
            FROM downstream.inbox GROUP BY event_id ORDER BY event_id
            """;
    private static final String ACTIVITY = """
            SELECT event_id, account_id, signed_amount, id
            FROM downstream.account_activity ORDER BY event_id, id
            """;

    record Counts(long inboxRows, long activityRows) {}

    private I6EventMerge() {}

    static Counts compare(Connection ledger, Connection downstream, Findings findings) throws SQLException {
        try (PreparedStatement events = query(ledger, EVENTS);
             PreparedStatement inboxQuery = query(downstream, INBOX);
             PreparedStatement activityQuery = query(downstream, ACTIVITY)) {
            inboxQuery.setString(1, I6Data.CONSUMER);
            try (ResultSet e = events.executeQuery();
                 Rows inbox = new Rows(inboxQuery.executeQuery());
                 Rows activity = new Rows(activityQuery.executeQuery())) {
                long[] inboxRows = {0};
                long[] activityRows = {0};
                while (e.next()) {
                    UUID event = e.getObject(1, UUID.class);
                    matchInbox(event, inbox, findings, inboxRows);
                    List<Activity> rows = effectsOf(event, activity, findings, activityRows);
                    checkEffects(event, rows, transfer(e), findings);
                }
                while (inbox.present()) {
                    inboxOrphan(inbox, findings, inboxRows);
                }
                while (activity.present()) {
                    effectOrphan(activity, findings, activityRows);
                }
                return new Counts(inboxRows[0], activityRows[0]);
            }
        }
    }

    /** The event's inbox rows: any consumer's row with an event the outbox lacks is an orphan. */
    private static void matchInbox(UUID event, Rows inbox, Findings findings, long[] rows) throws SQLException {
        while (inbox.present() && POSTGRES_ORDER.compare(inbox.event(), event) < 0) {
            inboxOrphan(inbox, findings, rows);
        }
        if (inbox.present() && inbox.event().equals(event)) {
            if (!inbox.rs.getBoolean(2)) {
                findings.add("I6.inbox-missing", event.toString());
            }
            rows[0] += inbox.rs.getLong(3);
            inbox.advance();
        } else {
            findings.add("I6.inbox-missing", event.toString());
        }
    }

    private static void inboxOrphan(Rows inbox, Findings findings, long[] rows) throws SQLException {
        findings.add("I6.inbox-orphan", inbox.event().toString());
        rows[0] += inbox.rs.getLong(3);
        inbox.advance();
    }

    /** The event's effect rows, after recording any effect rows of events the outbox lacks. */
    private static List<Activity> effectsOf(UUID event, Rows activity, Findings findings, long[] rows)
            throws SQLException {
        while (activity.present() && POSTGRES_ORDER.compare(activity.event(), event) < 0) {
            effectOrphan(activity, findings, rows);
        }
        List<Activity> effects = new ArrayList<>(EFFECTS_PER_EVENT);
        while (activity.present() && activity.event().equals(event)) {
            effects.add(new Activity(activity.rs.getString(2), activity.rs.getLong(3)));
            rows[0]++;
            activity.advance();
        }
        return effects;
    }

    private static void effectOrphan(Rows activity, Findings findings, long[] rows) throws SQLException {
        findings.add("I6.orphan-effect", Long.toString(activity.rs.getLong(4)));
        rows[0]++;
        activity.advance();
    }

    private static void checkEffects(UUID event, List<Activity> rows, Transfer t, Findings findings) {
        String subject = event.toString();
        if (rows.size() < EFFECTS_PER_EVENT) {
            findings.add("I6.effect-missing", subject);
        } else if (rows.size() > EFFECTS_PER_EVENT) {
            findings.add("I6.effect-duplicate", subject);
        } else if (!effectMatches(rows, t)) {
            findings.add("I6.effect-mismatch", subject);
        }
    }

    /** Exactly (debit account, -amount) and (credit account, +amount), in either row order. */
    private static boolean effectMatches(List<Activity> rows, Transfer t) {
        if (t == null) {
            return false;
        }
        Activity debit = new Activity(t.debit(), -t.amount());
        Activity credit = new Activity(t.credit(), t.amount());
        return (rows.get(0).equals(debit) && rows.get(1).equals(credit))
                || (rows.get(0).equals(credit) && rows.get(1).equals(debit));
    }

    private record Transfer(String debit, String credit, long amount) {}

    /** The event's transfer, or null when the outbox row names a transfer that does not exist. */
    private static Transfer transfer(ResultSet e) throws SQLException {
        String debit = e.getString(2);
        return debit == null ? null : new Transfer(debit, e.getString(3), e.getLong(4));
    }

    private static PreparedStatement query(Connection c, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        ps.setFetchSize(Db.FETCH);
        return ps;
    }

    /** A result set read one row ahead, so a merge can look at the next event id before taking it. */
    private static final class Rows implements AutoCloseable {
        final ResultSet rs;
        private boolean present;
        private UUID event;

        Rows(ResultSet rs) throws SQLException {
            this.rs = rs;
            advance();
        }

        boolean present() {
            return present;
        }

        UUID event() {
            return event;
        }

        void advance() throws SQLException {
            present = rs.next();
            event = present ? rs.getObject(1, UUID.class) : null;
        }

        @Override
        public void close() throws SQLException {
            rs.close();
        }
    }
}
