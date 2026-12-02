package ledgerline.recon;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ledgerline.api.ApiProblem;

/** Matches settlement file rows to nostro movements by transfer id. Pure: no database, no clock. */
final class Reconciler {

    static final Comparator<ReconBreak> REPORT_ORDER = Comparator
            .comparing(ReconBreak::type)
            // by text, which is Postgres's uuid order too; UUID.compareTo reads the halves as signed longs
            .thenComparing(b -> b.transferRef().toString())
            .thenComparing(b -> b.bankRef() == null ? "" : b.bankRef());

    private Reconciler() {
    }

    /**
     * @param rows the file rows; transfer refs are unique (the parser rejects repeats)
     * @param ledger the ledger side for the request's value date: every nostro movement on that date plus
     *     every nostro movement a row names, one per transfer
     */
    static ReconReport reconcile(List<BankRow> rows, List<LedgerMovement> ledger) {
        Map<UUID, LedgerMovement> byTransfer = new HashMap<>();
        ledger.forEach(m -> byTransfer.put(m.transferId(), m));

        List<ReconBreak> breaks = new ArrayList<>();
        int matched = 0;
        for (BankRow row : rows) {
            LedgerMovement movement = byTransfer.remove(row.transferRef());
            if (movement == null) {
                breaks.add(new ReconBreak(BreakType.MISSING_IN_LEDGER, row.transferRef(), row.bankRef(), null,
                        row.signedAmount(), null, row.valueDate()));
                continue;
            }
            List<ReconBreak> pair = comparePair(row, movement);
            breaks.addAll(pair);
            if (pair.isEmpty()) {
                matched++;
            }
        }
        byTransfer.values().forEach(m -> breaks.add(new ReconBreak(BreakType.MISSING_IN_BANK, m.transferId(), null,
                m.signedAmount(), null, m.date(), null)));

        breaks.sort(REPORT_ORDER);
        long drift = totalDrift(breaks);
        return new ReconReport(rows.size(), matched, List.copyOf(breaks), drift);
    }

    /** A file of enough breaks at the amount cap can pass Long.MAX_VALUE; that is refused, not wrapped. */
    private static long totalDrift(List<ReconBreak> breaks) {
        long total = 0;
        for (ReconBreak b : breaks) {
            try {
                total = Math.addExact(total, b.drift());
            } catch (ArithmeticException e) {
                throw ApiProblem.badRequest(SettlementCsv.VALIDATION_FAILED,
                        "the total discrepancy of this file is too large to report");
            }
        }
        return total;
    }

    /** A matched pair gives an amount break, a date break, both, or neither. */
    private static List<ReconBreak> comparePair(BankRow row, LedgerMovement movement) {
        List<ReconBreak> found = new ArrayList<>(2);
        if (row.signedAmount() != movement.signedAmount()) {
            found.add(new ReconBreak(BreakType.AMOUNT_MISMATCH, row.transferRef(), row.bankRef(),
                    movement.signedAmount(), row.signedAmount(), movement.date(), row.valueDate()));
        }
        if (!row.valueDate().equals(movement.date())) {
            found.add(new ReconBreak(BreakType.DATE_MISMATCH, row.transferRef(), row.bankRef(),
                    movement.signedAmount(), row.signedAmount(), movement.date(), row.valueDate()));
        }
        return found;
    }
}
