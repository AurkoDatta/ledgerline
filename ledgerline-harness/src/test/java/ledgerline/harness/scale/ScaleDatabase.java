package ledgerline.harness.scale;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import javax.sql.DataSource;

import ledgerline.harness.support.AppImage;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * A Postgres with the production schema and grants: the api role is started once against it so its
 * own Flyway run creates the schema, then stopped. Nothing else of the topology is needed to load
 * and check a ledger.
 */
final class ScaleDatabase implements AutoCloseable {

    private static final Map<String, String> PASSWORDS = Map.of(
            "OWNER", "scale-owner", "APP", "scale-app", "RELAY", "scale-relay",
            "CONSUMER", "scale-consumer", "CHECKER", "scale-checker");

    private final Network network = Network.newNetwork();
    private final PostgreSQLContainer postgres;

    private ScaleDatabase() {
        postgres = new PostgreSQLContainer("postgres:18.7")
                .withNetwork(network)
                .withNetworkAliases("postgres")
                .withDatabaseName("ledgerline")
                .withCopyFileToContainer(MountableFile.forHostPath(AppImage.ROLES),
                        "/docker-entrypoint-initdb.d/01-roles.sql")
                .withCommand("postgres", "-c", "shared_buffers=512MB", "-c", "max_wal_size=4GB")
                .withEnv(passwordEnv());
    }

    static ScaleDatabase start() {
        ScaleDatabase db = new ScaleDatabase();
        try {
            db.postgres.start();
            db.migrate();
            return db;
        } catch (RuntimeException e) {
            db.close();
            throw e;
        }
    }

    private void migrate() {
        Map<String, String> env = new java.util.HashMap<>(passwordEnv());
        env.put("LEDGERLINE_ROLE", "api");
        env.put("LEDGERLINE_DB_HOST", "postgres");
        env.put("LEDGERLINE_API_KEY", "scale-api-key");
        try (GenericContainer<?> api = new GenericContainer<>(AppImage.IMAGE)
                .withNetwork(network)
                .withEnv(env)
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(120)))) {
            api.start();
        }
    }

    /** The container's superuser, for the loader: it may switch triggers off for a bulk load. */
    Connection superuser() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    /** The checker's read-only role, as in a harness run. */
    DataSource checker() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(postgres.getJdbcUrl());
        ds.setUser("ledgerline_checker");
        ds.setPassword(PASSWORDS.get("CHECKER"));
        return ds;
    }

    @Override
    public void close() {
        postgres.stop();
        network.close();
    }

    private static Map<String, String> passwordEnv() {
        Map<String, String> env = new java.util.HashMap<>();
        PASSWORDS.forEach((role, password) -> env.put("LEDGERLINE_" + role + "_PASSWORD", password));
        return env;
    }
}
