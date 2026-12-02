package ledgerline.consumer;

import java.sql.SQLException;

/** Tells a database refusal of the data itself from a transient failure. */
final class DataErrors {

    private static final int MAX_REASON = 500;

    private DataErrors() {
    }

    /**
     * SQLSTATE class 22 (data exception, such as a timestamp out of range or a NUL in text) or 23
     * (integrity constraint violation). Retrying the same record can never succeed. Everything else,
     * such as a lost connection, a timeout or a lock conflict, is worth retrying.
     */
    static boolean isDataError(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null
                    && (sql.getSQLState().startsWith("22") || sql.getSQLState().startsWith("23"))) {
                return true;
            }
        }
        return false;
    }

    /** The database's own message, trimmed for the dead-letter row. */
    static String describe(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                String message = sql.getSQLState() + " " + sql.getMessage();
                return message.length() > MAX_REASON ? message.substring(0, MAX_REASON) : message;
            }
        }
        return String.valueOf(error.getMessage());
    }
}
