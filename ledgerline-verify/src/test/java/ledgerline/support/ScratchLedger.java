package ledgerline.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * A scratch Postgres with the real roles script and every real migration, applied in version order. Tests post clean data
 * through the normal constraints and corrupt it as superuser with triggers off.
 */
public final class ScratchLedger {

    private static final String IMAGE = "postgres:18.7";
    private static final Path ROLES = Path.of("..", "deploy", "postgres", "initdb", "01-roles.sql");
    private static final Path MIGRATIONS = Path.of("..", "ledgerline-schema", "src", "main", "resources", "db", "migration");
    private static final Map<String, String> PASSWORDS = Map.of(
            "ledgerline_owner", "owner-test", "ledgerline_app", "app-test", "ledgerline_relay", "relay-test",
            "ledgerline_consumer", "consumer-test", "ledgerline_checker", "checker-test");
    private static final PostgreSQLContainer CONTAINER = start();

    private ScratchLedger() {}

    private static PostgreSQLContainer start() {
        PostgreSQLContainer container = new PostgreSQLContainer(IMAGE) {
                    @Override
                    public String getHost() {
                        return "127.0.0.1";
                    }
                }
                .withDatabaseName("ledgerline")
                .withCopyFileToContainer(MountableFile.forHostPath(ROLES), "/docker-entrypoint-initdb.d/01-roles.sql")
                .withEnv("LEDGERLINE_OWNER_PASSWORD", PASSWORDS.get("ledgerline_owner"))
                .withEnv("LEDGERLINE_APP_PASSWORD", PASSWORDS.get("ledgerline_app"))
                .withEnv("LEDGERLINE_RELAY_PASSWORD", PASSWORDS.get("ledgerline_relay"))
                .withEnv("LEDGERLINE_CONSUMER_PASSWORD", PASSWORDS.get("ledgerline_consumer"))
                .withEnv("LEDGERLINE_CHECKER_PASSWORD", PASSWORDS.get("ledgerline_checker"));
        container.start();
        return container;
    }

    /** Drops the ledger and downstream schemas and applies every migration again, so each test starts empty. */
    public static void reset() {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS ledger CASCADE");
            s.execute("DROP SCHEMA IF EXISTS downstream CASCADE");
            for (Path migration : migrationsInOrder()) {
                s.execute(Files.readString(migration));
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("could not reset the scratch ledger", e);
        }
    }

    /** V1, V2, ... by version number, so V10 sorts after V9. */
    private static List<Path> migrationsInOrder() throws IOException {
        try (Stream<Path> files = Files.list(MIGRATIONS)) {
            return files.filter(f -> f.getFileName().toString().matches("V\\d+__.*\\.sql"))
                    .sorted(Comparator.comparingInt(ScratchLedger::version))
                    .toList();
        }
    }

    private static int version(Path migration) {
        String name = migration.getFileName().toString();
        return Integer.parseInt(name.substring(1, name.indexOf("__")));
    }

    public static String jdbcUrl() {
        return CONTAINER.getJdbcUrl();
    }

    public static Connection superuser() throws SQLException {
        return DriverManager.getConnection(CONTAINER.getJdbcUrl(), CONTAINER.getUsername(), CONTAINER.getPassword());
    }

    /** The data source the checker uses: the read-only checker role. */
    public static DataSource checkerDataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(CONTAINER.getJdbcUrl());
        ds.setUser("ledgerline_checker");
        ds.setPassword(PASSWORDS.get("ledgerline_checker"));
        return ds;
    }

    public static void createAccount(String id, boolean allowOverdraft) {
        run("INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES ('" + id + "', 'USD', " + allowOverdraft + ")");
    }

    /** Posts a transfer the way the app does, with every trigger and constraint active. */
    public static UUID post(String key, String debit, String credit, long amount) {
        return post(key, debit, credit, amount, true);
    }

    /** With {@code keyRow} false the transfer gets no idempotency_key row, as under the skip-idempotency switch. */
    public static UUID post(String key, String debit, String credit, long amount, boolean keyRow) {
        try (Connection c = superuser()) {
            c.setAutoCommit(false);
            UUID id = insertTransfer(c, key, debit, credit, amount);
            for (String account : debit.compareTo(credit) < 0 ? new String[] {debit, credit} : new String[] {credit, debit}) {
                insertEntry(c, id, account, account.equals(debit) ? "D" : "C", amount);
            }
            if (keyRow) {
                insertKeyRow(c, key, id);
            }
            c.commit();
            return id;
        } catch (SQLException e) {
            throw new IllegalStateException("could not post " + key, e);
        }
    }

    /** Stores a rejection under a key, as the app does for a 422. */
    public static void reject(String key) {
        run("INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body) "
                + "VALUES ('" + key + "', decode(repeat('00', 32), 'hex'), 422, '{}')");
    }

    /** Runs statements as superuser with triggers and foreign keys off, to build data the app could not. */
    public static void corrupt(String... statements) {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
            for (String sql : statements) {
                s.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("corruption failed", e);
        }
    }

    public static void run(String sql) {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }

    private static UUID insertTransfer(Connection c, String key, String debit, String credit, long amount)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ledger.transfer (idempotency_key, debit_account_id, credit_account_id, amount, currency) "
                        + "VALUES (?, ?, ?, ?, 'USD') RETURNING id")) {
            ps.setString(1, key);
            ps.setString(2, debit);
            ps.setString(3, credit);
            ps.setLong(4, amount);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static void insertEntry(Connection c, UUID transfer, String account, String direction, long amount)
            throws SQLException {
        long signed = direction.equals("C") ? amount : -amount;
        long balance;
        long seq;
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE ledger.account SET balance = balance + ?, entry_seq = entry_seq + 1 WHERE id = ? "
                        + "RETURNING balance, entry_seq")) {
            ps.setLong(1, signed);
            ps.setString(2, account);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                balance = rs.getLong(1);
                seq = rs.getLong(2);
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, transfer);
            ps.setString(2, account);
            ps.setString(3, direction);
            ps.setLong(4, amount);
            ps.setLong(5, seq);
            ps.setLong(6, balance);
            ps.executeUpdate();
        }
    }

    private static void insertKeyRow(Connection c, String key, UUID transfer) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body, transfer_id) "
                        + "VALUES (?, decode(repeat('00', 32), 'hex'), 201, '{}', ?)")) {
            ps.setString(1, key);
            ps.setObject(2, transfer);
            ps.executeUpdate();
        }
    }
}
