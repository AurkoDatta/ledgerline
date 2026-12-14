package ledgerline.support;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres container per test JVM, initialised with the same roles script as compose.
 */
public final class LedgerlinePostgres {

    public static final String IMAGE = "postgres:18.7";
    public static final String DATABASE = "ledgerline";
    public static final String API_KEY = "test-api-key";

    private static final Path ROLES_SCRIPT = findRolesScript();
    private static final Map<String, String> PASSWORDS = Map.of(
            "ledgerline_owner", "owner-test",
            "ledgerline_app", "app-test",
            "ledgerline_relay", "relay-test",
            "ledgerline_consumer", "consumer-test",
            "ledgerline_checker", "checker-test");

    private static final PostgreSQLContainer CONTAINER = start();

    private LedgerlinePostgres() {
    }

    private static PostgreSQLContainer start() {
        PostgreSQLContainer container = new PostgreSQLContainer(IMAGE) {
                    @Override
                    public String getHost() {
                        return "127.0.0.1";
                    }
                }
                .withDatabaseName(DATABASE)
                .withCopyFileToContainer(MountableFile.forHostPath(ROLES_SCRIPT),
                        "/docker-entrypoint-initdb.d/01-roles.sql")
                .withEnv("LEDGERLINE_OWNER_PASSWORD", password("ledgerline_owner"))
                .withEnv("LEDGERLINE_APP_PASSWORD", password("ledgerline_app"))
                .withEnv("LEDGERLINE_RELAY_PASSWORD", password("ledgerline_relay"))
                .withEnv("LEDGERLINE_CONSUMER_PASSWORD", password("ledgerline_consumer"))
                .withEnv("LEDGERLINE_CHECKER_PASSWORD", password("ledgerline_checker"));
        container.start();
        return container;
    }

    /** Walks up from the working directory, so tests run from the module or the repository root. */
    private static Path findRolesScript() {
        Path relative = Path.of("deploy", "postgres", "initdb", "01-roles.sql");
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Cannot find " + relative + " above " + Path.of("").toAbsolutePath());
    }

    /** The properties a running api role needs against this container, as key=value pairs. */
    public static String[] springProperties() {
        return new String[] {
                "spring.datasource.url=" + jdbcUrl(),
                "spring.datasource.password=" + password("ledgerline_app"),
                "spring.flyway.password=" + password("ledgerline_owner"),
                "ledgerline.api-key=" + API_KEY};
    }

    /**
     * Applies every migration as the owner, the way the api role does at startup. For tests that run
     * another role first, since only the api role migrates. Safe to call again.
     */
    public static void migrate() {
        Flyway.configure()
                .dataSource(jdbcUrl(), "ledgerline_owner", password("ledgerline_owner"))
                .defaultSchema("flyway")
                .schemas("flyway")
                .locations("classpath:db/migration")
                .load()
                .migrate();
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

    public static Connection connect(String role) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), role, password(role));
    }

    /** The container's superuser, for tests that need to bypass the app's grants. */
    public static Connection connectAsSuperuser() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), CONTAINER.getUsername(), CONTAINER.getPassword());
    }
}
