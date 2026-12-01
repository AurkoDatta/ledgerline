package ledgerline.transfer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import ledgerline.account.AccountService;

/** Helpers shared by the posting tests. Every id is unique so tests can share one database. */
final class PostingFixture {

    private PostingFixture() {
    }

    static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    static String key() {
        return "k-" + UUID.randomUUID();
    }

    /** Stand-in for the canonical request hash, which the API layer computes. */
    static byte[] hash(TransferRequest r) {
        String canonical = String.join("\n", r.debitAccountId(), r.creditAccountId(), Long.toString(r.amount()),
                r.currency(), r.reference() == null ? "" : r.reference());
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    static TransferRequest usd(String debit, String credit, long amount) {
        return new TransferRequest(debit, credit, amount, "USD", null);
    }

    static PostingOutcome post(PostingService posting, TransferRequest r) {
        return posting.post(key(), hash(r), r);
    }

    /** Opens a USD account and, if amount is positive, funds it from a new overdraft account. */
    static String fundedAccount(AccountService accounts, PostingService posting, long amount) {
        String funding = id("funding");
        String account = id("acct");
        accounts.open(funding, "USD", true);
        accounts.open(account, "USD", false);
        if (amount > 0) {
            PostingOutcome outcome = post(posting, usd(funding, account, amount));
            if (!(outcome instanceof PostingOutcome.Posted)) {
                throw new IllegalStateException("Funding failed: " + outcome);
            }
        }
        return account;
    }
}
