package ledgerline.api;

import java.math.BigDecimal;

/** The POST /v1/transfers body as received. The amount is read as a decimal so fractions can be refused. */
public record TransferRequestBody(
        String debitAccountId,
        String creditAccountId,
        BigDecimal amount,
        String currency,
        String reference) {
}
