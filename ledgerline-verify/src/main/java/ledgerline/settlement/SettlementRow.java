package ledgerline.settlement;

import java.time.LocalDate;
import java.util.UUID;

/** One settlement file row. */
record SettlementRow(
        String bankRef, LocalDate valueDate, Direction direction, long amount, String currency, UUID transferRef) {

    String toCsvLine() {
        return String.join(",", bankRef, valueDate.toString(), direction.name(), Long.toString(amount), currency,
                transferRef.toString());
    }
}
