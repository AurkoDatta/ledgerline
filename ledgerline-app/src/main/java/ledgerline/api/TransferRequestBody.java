package ledgerline.api;

import tools.jackson.databind.JsonNode;

/**
 * The POST /v1/transfers body as received. The amount is kept as the raw JSON value so that only a
 * JSON integer is accepted: strings, fractions and exponents are refused, never coerced.
 */
public record TransferRequestBody(
        String debitAccountId,
        String creditAccountId,
        JsonNode amount,
        String currency,
        String reference) {
}
