package ledgerline.checker;

import java.util.List;

/** The invariant sets. {@link #ALL} is Stage 1 plus I6, in id order. */
public final class Invariants {

    public static final List<Invariant> STAGE1 = List.of(
            new I1Conservation(), new I2Balance(), new I3Idempotency(), new I4Durability(),
            new I5Indefinite(), new I7DerivedBalances(), new I8Overdraft());

    public static final List<Invariant> ALL = List.of(
            new I1Conservation(), new I2Balance(), new I3Idempotency(), new I4Durability(),
            new I5Indefinite(), new I6EffectivelyOnce(), new I7DerivedBalances(), new I8Overdraft());

    private Invariants() {}
}
