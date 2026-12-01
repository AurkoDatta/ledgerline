package ledgerline.api;

/** The PUT /v1/accounts/{accountId} body as received. */
public record AccountRequestBody(String currency, Boolean allowOverdraft) {
}
