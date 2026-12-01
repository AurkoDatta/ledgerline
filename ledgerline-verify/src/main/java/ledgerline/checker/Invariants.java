package ledgerline.checker;

import java.util.List;

/** The invariant sets. Stage 2 adds I6 and the set that includes it. */
public final class Invariants {

    public static final List<Invariant> STAGE1 = List.of(
            new I1Conservation(), new I2Balance(), new I3Idempotency(), new I4Durability(),
            new I5Indefinite(), new I7DerivedBalances(), new I8Overdraft());

    private Invariants() {}
}
