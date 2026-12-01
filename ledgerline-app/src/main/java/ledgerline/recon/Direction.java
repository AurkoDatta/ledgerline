package ledgerline.recon;

/** Side of a ledger entry on the nostro account: {@code C} is money into the nostro, {@code D} out of it. */
enum Direction {
    D(-1),
    C(1);

    private final int sign;

    Direction(int sign) {
        this.sign = sign;
    }

    long signed(long amount) {
        return sign * amount;
    }

    static Direction parse(String value) {
        return switch (value) {
            case "D" -> D;
            case "C" -> C;
            default -> throw new IllegalArgumentException("direction must be D or C");
        };
    }

    static Direction fromEntry(char entryDirection) {
        return parse(String.valueOf(entryDirection));
    }
}
