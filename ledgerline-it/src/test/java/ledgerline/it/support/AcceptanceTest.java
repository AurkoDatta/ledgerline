package ledgerline.it.support;

import java.net.URI;
import java.util.Optional;
import ledgerline.LedgerlineApplication;
import ledgerline.checker.CheckContext;
import ledgerline.checker.RunInfo;
import ledgerline.client.ClientSettings;
import ledgerline.client.LedgerClient;
import ledgerline.history.History;
import ledgerline.history.HistoryRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Starts the api role in-process on a random port against the shared container, with Flyway as
 * the owner role and the app as the app role, the same split as in compose.
 */
@SpringBootTest(classes = LedgerlineApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("api")
public abstract class AcceptanceTest {

    public static final String API_KEY = "acceptance-test-key";

    @LocalServerPort
    protected int port;

    protected HistoryRecorder history;
    protected LedgerClient client;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", AcceptanceDatabase::jdbcUrl);
        registry.add("spring.datasource.password", () -> AcceptanceDatabase.password("ledgerline_app"));
        registry.add("spring.flyway.password", () -> AcceptanceDatabase.password("ledgerline_owner"));
        registry.add("ledgerline.api-key", () -> API_KEY);
    }

    @BeforeEach
    void freshLedger() {
        AcceptanceDatabase.wipe();
        history = new HistoryRecorder();
        client = new LedgerClient(
                URI.create("http://localhost:" + port), API_KEY, history, System.nanoTime(), clientSettings());
    }

    /** The default settings of DESIGN.md 3.4, so the tests follow the same retry rules as the harness. */
    protected ClientSettings clientSettings() {
        return ClientSettings.DEFAULT;
    }

    protected CheckContext checkContext(History recorded) {
        return new CheckContext(AcceptanceDatabase.checkerDataSource(), Optional.empty(), recorded, RunInfo.unnamed());
    }
}
