package ledgerline.transfer;

/** Business rejections. Each is stored under the idempotency key and replayed on retry. */
public enum RejectionCode {
    ACCOUNT_NOT_FOUND("An account in the transfer does not exist."),
    CURRENCY_MISMATCH("The accounts and the transfer do not share one currency."),
    INSUFFICIENT_FUNDS("The debit account does not allow overdraft and its balance is below the amount.");

    private final String detail;

    RejectionCode(String detail) {
        this.detail = detail;
    }

    public String detail() {
        return detail;
    }
}
