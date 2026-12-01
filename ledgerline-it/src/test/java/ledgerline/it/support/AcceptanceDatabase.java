package ledgerline.it.support;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres container per test JVM, initialised with the same roles script as compose. The app
 * creates the schema itself through Flyway; tests only wipe the data between runs.
 */
public final class AcceptanceDatabase {

    public static final String DATABASE = "ledgerline";
    private static final String IMAGE = "postgres:18.7";
    private static final Path ROLES = Path.of("..", "deploy", "postgres", "initdb", "01-roles.sql");
    private static final Map<String, String> PASSWORDS = Map.of(
            "ledgerline_owner", "owner-test", "ledgerline_app", "app-test", "ledgerline_relay", "relay-test",
            "ledgerline_consumer", "consumer-test", "ledgerline_checker", "checker-test");
    private static final PostgreSQLContainer CONTAINER = start();

    private AcceptanceDatabase() {}

    private static PostgreSQLContainer start() {
        PostgreSQLContainer container = new PostgreSQLContainer(IMAGE)
                .withDatabaseName(DATABASE)
                .withCopyFileToContainer(MountableFile.forHostPath(ROLES), "/docker-entrypoint-initdb.d/01-roles.sql")
                .withEnv("LEDGERLINE_OWNER_PASSWORD", PASSWORDS.get("ledgerline_owner"))
                .withEnv("LEDGERLINE_APP_PASSWORD", PASSWORDS.get("ledgerline_app"))
                .withEnv("LEDGERLINE_RELAY_PASSWORD", PASSWORDS.get("ledgerline_relay"))
                .withEnv("LEDGERLINE_CONSUMER_PASSWORD", PASSWORDS.get("ledgerline_consumer"))
                .withEnv("LEDGERLINE_CHECKER_PASSWORD", PASSWORDS.get("ledgerline_checker"));
        container.start();
        return container;
    }

    public static String jdbcUrl() {
        return CONTAINER.getJdbcUrl();
    }

    public static String password(String role) {
        String password = PASSWORDS.get(role);
        if (password == null) {
            throw new IllegalArgumentException("Unknown role " + role);
        }
        return password;
    }

    /** The data source the checker uses: the read-only checker role. */
    public static DataSource checkerDataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(jdbcUrl());
        ds.setUser("ledgerline_checker");
        ds.setPassword(password("ledgerline_checker"));
        return ds;
    }

    /**
     * Empties the ledger tables so each test starts from nothing. The append-only triggers also
     * stop the owner, so this runs as superuser with triggers off, which is how a test may do it.
     * Does nothing before the app has created the schema.
     */
    public static void wipe() {
        try (Connection c = DriverManager.getConnection(
                        CONTAINER.getJdbcUrl(), CONTAINER.getUsername(), CONTAINER.getPassword());
                Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
            s.execute("TRUNCATE ledger.entry, ledger.idempotency_key, ledger.transfer, ledger.account "
                    + "RESTART IDENTITY CASCADE");
        } catch (SQLException e) {
            throw new IllegalStateException("could not wipe the ledger: " + e.getMessage(), e);
        }
    }

    /** Number of transfers stored under a key. */
    public static long transfersWithKey(String key) {
        try (Connection c = checkerDataSource().getConnection();
                var ps = c.prepareStatement("SELECT count(*) FROM ledger.transfer WHERE idempotency_key = ?")) {
            ps.setString(1, key);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
