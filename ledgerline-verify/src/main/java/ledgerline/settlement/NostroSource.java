package ledgerline.settlement;

import java.time.LocalDate;
import java.util.List;

/** Reads the nostro movements for a value date. The database-backed reader comes with the engine. */
public interface NostroSource {

    /** Every nostro movement whose {@code posted_at} falls on {@code valueDate} in UTC, in any order. */
    List<NostroMovement> movementsOn(LocalDate valueDate);
}
