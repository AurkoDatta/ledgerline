package ledgerline.harness.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Optional;

import ledgerline.checker.CheckContext;
import ledgerline.checker.CheckReport;
import ledgerline.checker.Checker;
import ledgerline.checker.CheckResult;
import ledgerline.checker.Invariants;
import ledgerline.checker.RunInfo;
import ledgerline.checker.Status;
import ledgerline.history.History;
import ledgerline.history.HistoryReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bulk loader's data, written with every trigger and foreign key on, is accepted by the database
 * and passes every invariant. The fast load at scale writes the same rows with triggers off.
 */
@Tag("checker-scale")
class BulkLoaderShapeIT {

    @Test
    void aSmallLoadWithTriggersOnPassesEveryInvariant(@TempDir Path dir) throws Exception {
        BulkLoader loader = new BulkLoader(20, 1_000);
        Path historyFile = dir.resolve("history.jsonl.gz");
        try (ScaleDatabase db = ScaleDatabase.start(); Connection c = db.superuser()) {
            loader.load(c, false);
            loader.writeHistory(c, historyFile);
            ScaleCounts.assertComplete(c, loader.operations());

            History history = HistoryReader.read(historyFile);
            assertThat(history.attempts()).hasSize((int) loader.operations());
            CheckReport report = Checker.run(
                    new CheckContext(db.checker(), Optional.of(db.checker()), history, RunInfo.unnamed()),
                    Invariants.ALL);

            assertThat(report.results()).extracting(CheckResult::status).containsOnly(Status.PASS);
            assertThat(report.passed()).as(report.toJson()).isTrue();
        }
        assertThat(Files.size(historyFile)).isPositive();
    }
}
