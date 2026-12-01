package ledgerline.api;

import java.math.BigInteger;
import java.util.regex.Pattern;

import ledgerline.transfer.TransferRequest;
import tools.jackson.databind.JsonNode;

/** Validation at the API boundary. Anything that passes here also passes the schema's CHECKs. */
final class RequestRules {

    static final String VALIDATION_FAILED = "VALIDATION_FAILED";

    private static final Pattern ACCOUNT_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final BigInteger MAX_AMOUNT = BigInteger.valueOf(1_000_000_000_000_000L);
    private static final int MAX_REFERENCE = 64;

    private RequestRules() {
    }

    static String accountId(String value, String field) {
        return require(value != null && ACCOUNT_ID.matcher(value).matches(),
                value, field + " must match " + ACCOUNT_ID.pattern());
    }

    static String currency(String value) {
        return require(value != null && CURRENCY.matcher(value).matches(),
                value, "currency must be three upper-case letters");
    }

    static String idempotencyKey(String value) {
        return require(IDEMPOTENCY_KEY.matcher(value).matches(),
                value, "Idempotency-Key must match " + IDEMPOTENCY_KEY.pattern());
    }

    /** A JSON integer of minor units only: "100", 100.0, 1e2 and 12.5 are refused rather than coerced. */
    static long amount(JsonNode value) {
        boolean integer = value != null && value.isIntegralNumber();
        BigInteger amount = integer ? value.bigIntegerValue() : null;
        if (amount == null || amount.signum() <= 0 || amount.compareTo(MAX_AMOUNT) > 0) {
            throw ApiProblem.badRequest(VALIDATION_FAILED,
                    "amount must be a JSON integer of minor units from 1 to " + MAX_AMOUNT);
        }
        return amount.longValueExact();
    }

    static String reference(String value) {
        return require(value == null || (!value.isEmpty() && value.length() <= MAX_REFERENCE),
                value, "reference must be 1 to " + MAX_REFERENCE + " characters when present");
    }

    static TransferRequest transfer(TransferRequestBody body) {
        if (body == null) {
            throw ApiProblem.badRequest(VALIDATION_FAILED, "A JSON body is required");
        }
        TransferRequest request = new TransferRequest(
                accountId(body.debitAccountId(), "debitAccountId"),
                accountId(body.creditAccountId(), "creditAccountId"),
                amount(body.amount()),
                currency(body.currency()),
                reference(body.reference()));
        if (request.debitAccountId().equals(request.creditAccountId())) {
            throw ApiProblem.badRequest("SAME_ACCOUNT", "debitAccountId and creditAccountId must differ");
        }
        return request;
    }

    private static String require(boolean valid, String value, String detail) {
        if (!valid) {
            throw ApiProblem.badRequest(VALIDATION_FAILED, detail);
        }
        return value;
    }
}
