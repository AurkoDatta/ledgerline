package ledgerline.workload;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * The full operation list of a run, generated up front from a seed so that the same seed always
 * gives the same operations. Executing the list is the caller's job.
 */
public record Workload(
        String fundingAccountId,
        List<AccountSpec> accounts,
        List<TransferSpec> mints,
        List<TransferSpec> transfers) {

    private static final String FUNDING_ID = "funding";

    public Workload {
        accounts = List.copyOf(accounts);
        mints = List.copyOf(mints);
        transfers = List.copyOf(transfers);
    }

    public static Workload generate(WorkloadConfig config) {
        SplittableRandom random = new SplittableRandom(config.seed());
        List<AccountSpec> accounts = new ArrayList<>();
        accounts.add(new AccountSpec(FUNDING_ID, config.currency(), true));
        for (int i = 1; i <= config.accounts(); i++) {
            accounts.add(new AccountSpec(accountId(i), config.currency(), false));
        }
        List<TransferSpec> mints = new ArrayList<>();
        for (int i = 1; i <= config.accounts(); i++) {
            mints.add(new TransferSpec(
                    config.keyPrefix() + "-mint-" + pad(i), FUNDING_ID, accountId(i),
                    config.mintPerAccount(), config.currency(), null));
        }
        List<TransferSpec> transfers = new ArrayList<>();
        for (int i = 1; i <= config.transfers(); i++) {
            transfers.add(transfer(config, random, i));
        }
        return new Workload(FUNDING_ID, accounts, mints, transfers);
    }

    /** Total minted into ordinary accounts if every mint is applied. */
    public long mintedTotal() {
        return mints.stream().mapToLong(TransferSpec::amount).sum();
    }

    private static TransferSpec transfer(WorkloadConfig config, SplittableRandom random, int n) {
        int debit = 1 + random.nextInt(config.accounts());
        int credit = 1 + random.nextInt(config.accounts() - 1);
        if (credit >= debit) {
            credit++;
        }
        long amount = 1 + random.nextLong(config.maxAmount());
        String reference = random.nextInt(10) < 3 ? "inv-" + n : null;
        return new TransferSpec(
                config.keyPrefix() + "-" + pad(n), accountId(debit), accountId(credit),
                amount, config.currency(), reference);
    }

    private static String accountId(int n) {
        return "acct-" + pad(n);
    }

    private static String pad(int n) {
        return String.format("%06d", n);
    }
}
