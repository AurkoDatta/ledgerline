package ledgerline.harness.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import ledgerline.checker.CheckContext;
import ledgerline.checker.CheckResult;
import ledgerline.checker.Invariant;
import ledgerline.checker.Invariants;
import ledgerline.checker.RunInfo;
import ledgerline.checker.Status;
import ledgerline.checker.Violation;
import ledgerline.history.History;
import ledgerline.history.HistoryReader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Every invariant on the largest single run the harness plans for. The history is read first and its
 * live heap is the baseline; each invariant is then measured on its own: live heap above that
 * baseline at its peak, and wall time. The size comes from {@code checker.scale.transfers}
 * (default 1,000,000) and the heap from the build's {@code checker.scale.heap}.
 */
@Tag("checker-scale")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CheckerScaleIT {

    static final long LIMIT_MIB = 512;
    static final long LIMIT_MILLIS = 60_000;

    private static final int ACCOUNTS = 100;
    private static final int TRANSFERS = Integer.getInteger("checker.scale.transfers", 1_000_000);
    private static final Path HISTORY = Path.of("target", "checker-scale", "history.jsonl.gz");

    private static ScaleDatabase db;
    private static BulkLoader loader;

    @BeforeAll
    static void load() throws Exception {
        result("setup", "max heap %d MiB, %d accounts, %d transfers plus %d mints", HeapWatch.maxHeapMiB(),
                ACCOUNTS, TRANSFERS, ACCOUNTS);
        db = ScaleDatabase.start();
        loader = new BulkLoader(ACCOUNTS, TRANSFERS);
        Files.createDirectories(HISTORY.getParent());
        long started = System.nanoTime();
        try (Connection c = db.superuser()) {
            loader.load(c, true);
            long loaded = System.nanoTime();
            loader.writeHistory(c, HISTORY);
            ScaleCounts.assertComplete(c, loader.operations());
            result("setup", "loaded %d operations in %d s, history written in %d s (%d MiB gzip)",
                    loader.operations(), (loaded - started) / 1_000_000_000,
                    (System.nanoTime() - loaded) / 1_000_000_000, Files.size(HISTORY) >> 20);
        }
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    @Order(1)
    void everyInvariantPassesAndIsMeasured() {
        List<CheckResult> results = new ArrayList<>();
        try (HeapWatch heap = new HeapWatch()) {
            HeapWatch.Measure<History> read = heap.measure(() -> readHistory());
            History history = read.value();
            result("baseline", "history read in %d ms: %d attempts, live heap %d MiB after reading",
                    read.millis(), history.attempts().size(), read.livePeakBytes() >> 20);
            assertThat(history.attempts()).hasSize((int) loader.operations());

            CheckContext ctx = new CheckContext(db.checker(), Optional.of(db.checker()), history, RunInfo.unnamed());
            for (Invariant invariant : Invariants.ALL) {
                HeapWatch.Measure<CheckResult> m = heap.measure(() -> invariant.check(ctx));
                CheckResult r = m.value();
                results.add(r);
                boolean over = m.aboveBeforeMiB() > LIMIT_MIB || m.millis() > LIMIT_MILLIS;
                result(invariant.id(), "%s, examined %d, violations %d, %d ms, peak live %d MiB above the "
                                + "baseline (%d MiB in all)%s", r.status(), r.examined(), r.violations(), m.millis(),
                        m.aboveBeforeMiB(), m.livePeakBytes() >> 20, over ? ", OVER A LIMIT" : "");
            }
        }
        assertThat(results).extracting(CheckResult::invariantId)
                .containsExactlyElementsOf(Invariants.ALL.stream().map(Invariant::id).toList());
        assertThat(results).allSatisfy(r -> assertThat(r.status()).as(r.invariantId()).isEqualTo(Status.PASS));
    }

    /**
     * Merge bugs show only over long ordered streams, so plant two faults in the middle of the big
     * ledger and expect exactly them: one event's inbox row gone, another event's effect doubled.
     */
    @Test
    @Order(2)
    void plantedFaultsAreFoundAtScale() throws Exception {
        String missing;
        String doubled;
        try (Connection c = db.superuser(); Statement st = c.createStatement()) {
            missing = eventOf(st, loader.operations() / 2);
            doubled = eventOf(st, loader.operations() / 3);
            st.execute("SET session_replication_role = replica");
            st.execute("DELETE FROM downstream.inbox WHERE event_id = '" + missing + "'");
            st.execute("INSERT INTO downstream.account_activity (event_id, transfer_id, account_id, signed_amount, "
                    + "posted_at) SELECT event_id, transfer_id, account_id, signed_amount, posted_at "
                    + "FROM downstream.account_activity WHERE event_id = '" + doubled + "' ORDER BY id LIMIT 1");
        }
        CheckResult r = Invariants.ALL.stream().filter(i -> i.id().equals("I6-effectively-once")).findFirst()
                .orElseThrow()
                .check(new CheckContext(db.checker(), Optional.of(db.checker()), null, RunInfo.unnamed()));

        result("planted", "I6 after planting: %s, violations %d, examples %s", r.status(), r.violations(),
                r.examples());
        assertThat(r.violations()).isEqualTo(2);
        assertThat(r.examples()).containsExactlyInAnyOrder(
                new Violation("I6.inbox-missing", missing), new Violation("I6.effect-duplicate", doubled));
    }

    private static String eventOf(Statement st, long n) throws Exception {
        try (ResultSet rs = st.executeQuery(
                "SELECT event_id::text FROM ledger.outbox ORDER BY id OFFSET " + (n - 1) + " LIMIT 1")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static History readHistory() {
        try {
            return HistoryReader.read(HISTORY);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void result(String item, String format, Object... args) {
        System.out.println("RESULT|" + item + "|" + format.formatted(args));
    }
}
