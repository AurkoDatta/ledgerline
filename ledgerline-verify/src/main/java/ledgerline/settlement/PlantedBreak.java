package ledgerline.settlement;

import java.time.LocalDate;
import java.util.UUID;

/**
 * One planted discrepancy, with the fields the engine's break row carries. A side that does not exist
 * (no bank row, or no ledger movement) has null amount, date and, for the bank side, reference.
 */
public record PlantedBreak(
        BreakType type,
        UUID transferRef,
        String bankRef,
        Long ledgerAmount,
        Long bankAmount,
        LocalDate ledgerDate,
        LocalDate bankDate) {}
