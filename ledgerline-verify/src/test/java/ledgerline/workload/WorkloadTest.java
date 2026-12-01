package ledgerline.workload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class WorkloadTest {

    private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final Pattern ACCOUNT = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");

    private static WorkloadConfig config(long seed) {
        return new WorkloadConfig(seed, "r1", 100, 2_000, 100_000, 50_000, "USD");
    }

    @Test
    void sameSeedGivesIdenticalWorkload() {
        assertThat(Workload.generate(config(42))).isEqualTo(Workload.generate(config(42)));
    }

    @Test
    void differentSeedGivesDifferentTransfers() {
        assertThat(Workload.generate(config(1)).transfers()).isNotEqualTo(Workload.generate(config(2)).transfers());
    }

    @Test
    void setupCreatesFundingAccountPlusOverdraftFreeAccountsAndMintsEachOne() {
        Workload w = Workload.generate(config(7));
        assertThat(w.accounts()).hasSize(101);
        AccountSpec funding = w.accounts().get(0);
        assertThat(funding.id()).isEqualTo(w.fundingAccountId());
        assertThat(funding.allowOverdraft()).isTrue();
        assertThat(w.accounts().subList(1, 101)).allMatch(a -> !a.allowOverdraft() && a.currency().equals("USD"));
        assertThat(w.mints()).hasSize(100);
        assertThat(w.mints()).allMatch(m -> m.debit().equals(funding.id()) && m.amount() == 100_000);
        assertThat(w.mintedTotal()).isEqualTo(100L * 100_000);
    }

    @Test
    void transfersAreValidAndNeverTouchTheFundingAccount() {
        Workload w = Workload.generate(config(9));
        assertThat(w.transfers()).hasSize(2_000);
        for (TransferSpec t : w.transfers()) {
            assertThat(t.debit()).isNotEqualTo(t.credit());
            assertThat(t.debit()).isNotEqualTo(w.fundingAccountId());
            assertThat(t.credit()).isNotEqualTo(w.fundingAccountId());
            assertThat(t.amount()).isBetween(1L, 50_000L);
            assertThat(t.currency()).isEqualTo("USD");
            assertThat(ACCOUNT.matcher(t.debit()).matches()).isTrue();
            if (t.reference() != null) {
                assertThat(t.reference().length()).isBetween(1, 64);
            }
        }
    }

    @Test
    void keysAreUniqueAndValid() {
        Workload w = Workload.generate(config(11));
        Set<String> keys = new HashSet<>();
        List.of(w.mints(), w.transfers()).forEach(list -> list.forEach(t -> keys.add(t.key())));
        assertThat(keys).hasSize(w.mints().size() + w.transfers().size());
        assertThat(keys).allMatch(k -> KEY.matcher(k).matches());
    }

    @Test
    void someTransfersExceedTheMintedBalanceSoOverdraftIsExercised() {
        WorkloadConfig tight = new WorkloadConfig(3, "r1", 10, 500, 1_000, 900, "USD");
        long over = Workload.generate(tight).transfers().stream().filter(t -> t.amount() > 500).count();
        assertThat(over).isPositive();
    }

    @Test
    void rejectsConfigsThatCannotProduceValidTransfers() {
        assertThatThrownBy(() -> new WorkloadConfig(1, "r1", 1, 10, 100, 50, "USD"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkloadConfig(1, "bad key!", 10, 10, 100, 50, "USD"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkloadConfig(1, "r1", 10, 10, 100, 50, "usd"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
