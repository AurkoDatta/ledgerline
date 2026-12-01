package ledgerline.recon;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import ledgerline.api.ApiProblem;

/** Parses and validates the settlement file (DESIGN 13.1.4). Errors name the 1-based line. */
final class SettlementCsv {

    static final String HEADER = "bank_ref,value_date,direction,amount,currency,transfer_ref";
    static final String VALIDATION_FAILED = "VALIDATION_FAILED";

    private static final Pattern BANK_REF = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");
    private static final Pattern DIGITS = Pattern.compile("^[0-9]{1,16}$");
    private static final long MAX_AMOUNT = 1_000_000_000_000_000L;
    private static final int FIELDS = 6;

    private SettlementCsv() {
    }

    static List<BankRow> parse(String body) {
        List<String> lines = lines(body);
        if (lines.isEmpty() || !lines.get(0).equals(HEADER)) {
            throw invalid(1, "the header must be exactly " + HEADER);
        }
        List<BankRow> rows = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (int i = 1; i < lines.size(); i++) {
            BankRow row = parseRow(lines.get(i), i + 1);
            if (!seen.add(row.transferRef())) {
                throw invalid(i + 1, "transfer_ref " + row.transferRef() + " is repeated");
            }
            rows.add(row);
        }
        return rows;
    }

    /** Splits on {@code \n}; one trailing newline is the end of the last row, not an empty row. */
    private static List<String> lines(String body) {
        List<String> lines = new ArrayList<>(List.of(body.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    private static BankRow parseRow(String line, int number) {
        String[] f = line.split(",", -1);
        if (f.length != FIELDS) {
            throw invalid(number, "expected " + FIELDS + " fields, got " + f.length);
        }
        if (!BANK_REF.matcher(f[0]).matches()) {
            throw invalid(number, "bank_ref must match " + BANK_REF.pattern());
        }
        LocalDate date = date(f[1], number);
        Direction direction = direction(f[2], number);
        long amount = amount(f[3], number);
        if (!f[4].equals(ReconConstants.CURRENCY)) {
            throw invalid(number, "currency must be " + ReconConstants.CURRENCY);
        }
        return new BankRow(f[0], date, direction.signed(amount), uuid(f[5], number));
    }

    private static LocalDate date(String value, int number) {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid(number, "value_date must be an ISO date");
        }
    }

    private static Direction direction(String value, int number) {
        try {
            return Direction.parse(value);
        } catch (IllegalArgumentException e) {
            throw invalid(number, "direction must be D or C");
        }
    }

    private static long amount(String value, int number) {
        if (!DIGITS.matcher(value).matches()) {
            throw invalid(number, "amount must be a positive integer");
        }
        long amount = Long.parseLong(value);
        if (amount < 1 || amount > MAX_AMOUNT) {
            throw invalid(number, "amount must be from 1 to " + MAX_AMOUNT);
        }
        return amount;
    }

    private static UUID uuid(String value, int number) {
        try {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equals(value.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException();
            }
            return parsed;
        } catch (IllegalArgumentException e) {
            throw invalid(number, "transfer_ref must be a UUID");
        }
    }

    private static ApiProblem invalid(int line, String detail) {
        return ApiProblem.badRequest(VALIDATION_FAILED, "line " + line + ": " + detail);
    }
}
