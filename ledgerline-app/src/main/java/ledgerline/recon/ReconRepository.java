package ledgerline.recon;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@Profile("api")
class ReconRepository {

    private static final int BATCH = 1000;

    private final JdbcClient jdbc;
    private final JdbcTemplate template;

    ReconRepository(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.template = template;
    }

    /**
     * The ledger side for a value date: every nostro entry whose transfer posted on that UTC day, plus every
     * nostro entry for a transfer the file names, whatever its date.
     */
    List<LedgerMovement> ledgerSide(LocalDate valueDate, List<UUID> namedTransfers) {
        Instant from = valueDate.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = valueDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        String named = namedTransfers.stream().map(UUID::toString).collect(Collectors.joining(","));
        return jdbc.sql("""
                        SELECT t.id, (t.posted_at AT TIME ZONE 'UTC')::date AS posted_date, e.direction, e.amount
                        FROM ledger.entry e JOIN ledger.transfer t ON t.id = e.transfer_id
                        WHERE e.account_id = :nostro
                          AND ((t.posted_at >= :from AND t.posted_at < :to)
                               OR t.id = ANY (string_to_array(:named, ',')::uuid[]))""")
                .param("nostro", ReconConstants.NOSTRO_ACCOUNT_ID)
                .param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC))
                .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC))
                .param("named", named)
                .query(ReconRepository::movement)
                .list();
    }

    /**
     * Stores the run and its breaks. Call inside one transaction. {@code finished_at} is the clock at the insert,
     * not the column default {@code now()}, which is the transaction start and would predate the matching.
     */
    ReconRun save(LocalDate valueDate, byte[] fileSha256, Instant startedAt, ReconReport report) {
        UUID runId = jdbc.sql("""
                        INSERT INTO ledger.recon_run (value_date, file_sha256, row_count, matched_count,
                                                      break_count, drift_amount, started_at, finished_at)
                        VALUES (:date, :sha, :rows, :matched, :breaks, :drift, :started, clock_timestamp())
                        RETURNING id""")
                .param("date", valueDate)
                .param("sha", fileSha256)
                .param("rows", report.rowCount())
                .param("matched", report.matched())
                .param("breaks", report.breaks().size())
                .param("drift", report.driftAmount())
                .param("started", OffsetDateTime.ofInstant(startedAt, ZoneOffset.UTC))
                .query(UUID.class)
                .single();
        template.batchUpdate("""
                        INSERT INTO ledger.recon_break (run_id, type, transfer_ref, bank_ref, ledger_amount,
                                                        bank_amount, ledger_date, bank_date)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                report.breaks(), BATCH, (ps, b) -> {
                    ps.setObject(1, runId);
                    ps.setString(2, b.type().name());
                    ps.setObject(3, b.transferRef());
                    ps.setString(4, b.bankRef());
                    ps.setObject(5, b.ledgerAmount(), Types.BIGINT);
                    ps.setObject(6, b.bankAmount(), Types.BIGINT);
                    ps.setObject(7, b.ledgerDate(), Types.DATE);
                    ps.setObject(8, b.bankDate(), Types.DATE);
                });
        return new ReconRun(runId, valueDate, HexFormat.of().formatHex(fileSha256), report.rowCount(),
                report.matched(), report.driftAmount(), report.breaks());
    }

    Optional<ReconRun> find(UUID runId) {
        return jdbc.sql("""
                        SELECT value_date, file_sha256, row_count, matched_count, drift_amount
                        FROM ledger.recon_run WHERE id = :id""")
                .param("id", runId)
                .query((rs, n) -> new ReconRun(runId, rs.getObject("value_date", LocalDate.class),
                        HexFormat.of().formatHex(rs.getBytes("file_sha256")), rs.getInt("row_count"),
                        rs.getInt("matched_count"), rs.getLong("drift_amount"), List.of()))
                .optional()
                .map(run -> new ReconRun(run.runId(), run.valueDate(), run.fileSha256(), run.rowCount(),
                        run.matched(), run.driftAmount(), breaks(runId)));
    }

    /** {@code drift_amount} of the latest run by {@code finished_at}; empty when there is none. */
    OptionalLong latestDrift() {
        return jdbc.sql("SELECT drift_amount FROM ledger.recon_run ORDER BY finished_at DESC, id DESC LIMIT 1")
                .query(Long.class)
                .optional()
                .map(OptionalLong::of)
                .orElse(OptionalLong.empty());
    }

    private List<ReconBreak> breaks(UUID runId) {
        return jdbc.sql("""
                        SELECT type, transfer_ref, bank_ref, ledger_amount, bank_amount, ledger_date, bank_date
                        FROM ledger.recon_break WHERE run_id = :id""")
                .param("id", runId)
                .query(ReconRepository::reconBreak)
                .list()
                .stream()
                .sorted(Reconciler.REPORT_ORDER)
                .toList();
    }

    private static LedgerMovement movement(ResultSet rs, int row) throws SQLException {
        Direction direction = Direction.fromEntry(rs.getString("direction").charAt(0));
        return new LedgerMovement(rs.getObject("id", UUID.class), rs.getObject("posted_date", LocalDate.class),
                direction.signed(rs.getLong("amount")));
    }

    private static ReconBreak reconBreak(ResultSet rs, int row) throws SQLException {
        return new ReconBreak(BreakType.valueOf(rs.getString("type")), rs.getObject("transfer_ref", UUID.class),
                rs.getString("bank_ref"), nullableLong(rs, "ledger_amount"), nullableLong(rs, "bank_amount"),
                rs.getObject("ledger_date", LocalDate.class), rs.getObject("bank_date", LocalDate.class));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
