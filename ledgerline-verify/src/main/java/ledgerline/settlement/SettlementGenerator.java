package ledgerline.settlement;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * Builds the simulated bank's settlement file for one value date. The same source contents, date, seed and
 * plant set always give the same file and manifest.
 */
public final class SettlementGenerator {

    private static final String EXTRA_ROW_CURRENCY = "USD";
    private static final int MAX_AMOUNT_SHIFT = 100;
    private static final long MAX_AMOUNT = 1_000_000_000_000_000L;

    private SettlementGenerator() {}

    /**
     * @param plants the discrepancy types to plant, each at most once; empty gives a clean file
     * @throws IllegalArgumentException if a movement is not on {@code valueDate} (UTC), two movements share a
     *     transfer id, or the source has too few movements to give each planted type its own
     */
    public static SettlementResult generate(NostroSource source, LocalDate valueDate, long seed, Set<BreakType> plants) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(valueDate, "valueDate");
        Objects.requireNonNull(plants, "plants");
        List<NostroMovement> movements = sortedMovements(
                Objects.requireNonNull(source.movementsOn(valueDate), "source returned null"), valueDate);
        Set<BreakType> wanted = EnumSet.noneOf(BreakType.class);
        wanted.addAll(plants);
        int needed = (int) wanted.stream().filter(t -> t != BreakType.MISSING_IN_LEDGER).count();
        if (movements.size() < needed) {
            throw new IllegalArgumentException(
                    "need at least " + needed + " movements to plant " + wanted + ", got " + movements.size());
        }

        Random random = new Random(seed);
        List<SettlementRow> rows = new ArrayList<>();
        for (int i = 0; i < movements.size(); i++) {
            rows.add(cleanRow(movements.get(i), i, random));
        }

        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < movements.size(); i++) {
            order.add(i);
        }
        Collections.shuffle(order, random);

        List<PlantedBreak> planted = new ArrayList<>();
        SettlementRow[] edited = rows.toArray(new SettlementRow[0]);
        int next = 0;
        for (BreakType type : BreakType.values()) {
            if (!wanted.contains(type) || type == BreakType.MISSING_IN_LEDGER) {
                continue;
            }
            int index = order.get(next++);
            planted.add(plantOn(type, movements.get(index), edited, index, random));
        }

        List<SettlementRow> out = new ArrayList<>();
        for (SettlementRow row : edited) {
            if (row != null) {
                out.add(row);
            }
        }
        if (wanted.contains(BreakType.MISSING_IN_LEDGER)) {
            planted.add(plantExtra(movements, valueDate, out, movements.size(), random));
        }
        planted.sort(Comparator.comparing(PlantedBreak::type));
        return new SettlementResult(valueDate, seed, out, planted);
    }

    private static List<NostroMovement> sortedMovements(List<NostroMovement> source, LocalDate valueDate) {
        List<NostroMovement> sorted = new ArrayList<>(source);
        Set<UUID> seen = new HashSet<>();
        for (NostroMovement m : sorted) {
            if (!seen.add(m.transferId())) {
                throw new IllegalArgumentException("duplicate transfer id " + m.transferId());
            }
            LocalDate date = utcDate(m);
            if (!date.equals(valueDate)) {
                throw new IllegalArgumentException(
                        "movement " + m.transferId() + " is on " + date + ", not " + valueDate);
            }
        }
        sorted.sort(Comparator.comparing(NostroMovement::postedAt).thenComparing(NostroMovement::transferId));
        return sorted;
    }

    private static LocalDate utcDate(NostroMovement movement) {
        return movement.postedAt().atZone(ZoneOffset.UTC).toLocalDate();
    }

    private static SettlementRow cleanRow(NostroMovement m, int index, Random random) {
        return new SettlementRow(bankRef(index, random), utcDate(m), m.direction(), m.amount(), m.currency(),
                m.transferId());
    }

    private static String bankRef(int index, Random random) {
        return String.format("BNK-%08X-%04d", random.nextInt(), index + 1);
    }

    /** Applies a planted type to the row at {@code index}; a dropped row becomes null in {@code rows}. */
    private static PlantedBreak plantOn(
            BreakType type, NostroMovement m, SettlementRow[] rows, int index, Random random) {
        SettlementRow row = rows[index];
        LocalDate ledgerDate = utcDate(m);
        switch (type) {
            case MISSING_IN_BANK -> {
                rows[index] = null;
                return new PlantedBreak(type, m.transferId(), null, m.amount(), null, ledgerDate, null);
            }
            case AMOUNT_MISMATCH -> {
                long shift = 1 + random.nextInt(MAX_AMOUNT_SHIFT);
                // stay inside the 1..10^15 amount range the file contract allows
                long wrong = m.amount() + shift <= MAX_AMOUNT ? m.amount() + shift : m.amount() - shift;
                rows[index] = new SettlementRow(row.bankRef(), row.valueDate(), row.direction(), wrong,
                        row.currency(), row.transferRef());
                return new PlantedBreak(type, m.transferId(), row.bankRef(), m.amount(), wrong, ledgerDate,
                        ledgerDate);
            }
            case DATE_MISMATCH -> {
                LocalDate wrong = ledgerDate.plusDays(random.nextBoolean() ? 1 : -1);
                rows[index] = new SettlementRow(row.bankRef(), wrong, row.direction(), row.amount(),
                        row.currency(), row.transferRef());
                return new PlantedBreak(type, m.transferId(), row.bankRef(), m.amount(), m.amount(), ledgerDate,
                        wrong);
            }
            default -> throw new IllegalArgumentException("not a row edit: " + type);
        }
    }

    /** Adds a row whose transfer_ref is on no ledger movement, at a seeded position. */
    private static PlantedBreak plantExtra(
            List<NostroMovement> movements, LocalDate valueDate, List<SettlementRow> rows, int index, Random random) {
        Set<UUID> known = new HashSet<>();
        movements.forEach(m -> known.add(m.transferId()));
        UUID unknown;
        do {
            unknown = new UUID(random.nextLong(), random.nextLong());
        } while (known.contains(unknown));
        long amount = 1 + random.nextInt(1_000_000);
        Direction direction = random.nextBoolean() ? Direction.D : Direction.C;
        SettlementRow extra = new SettlementRow(bankRef(index, random), valueDate, direction, amount,
                EXTRA_ROW_CURRENCY, unknown);
        rows.add(random.nextInt(rows.size() + 1), extra);
        return new PlantedBreak(BreakType.MISSING_IN_LEDGER, unknown, extra.bankRef(), null, amount, null,
                valueDate);
    }
}
