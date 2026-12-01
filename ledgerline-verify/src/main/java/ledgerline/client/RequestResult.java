package ledgerline.client;

import tools.jackson.databind.JsonNode;

/**
 * Final result of a request. {@code httpStatus}, {@code code} and {@code body} come from the last
 * attempt, which is the one that settled the request when the outcome is not indefinite.
 */
public record RequestResult(Outcome outcome, int attempts, Integer httpStatus, String code, JsonNode body) {

    /** Transfer id from a 201 body, or null. */
    public String transferId() {
        return body != null && body.hasNonNull("transferId") ? body.get("transferId").asString() : null;
    }
}
