package ledgerline.problem;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An RFC 9457 problem body with the two Ledgerline extension fields. {@code outcome} tells the
 * client whether a write may have been applied: {@code not_applied} or {@code unknown}. Reads change
 * nothing, so their errors leave it out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Problem(String type, String title, int status, String detail, String code, String outcome) {

    public static final String NOT_APPLIED = "not_applied";
    public static final String UNKNOWN = "unknown";

    public static Problem of(int status, String title, String code, String detail, String outcome) {
        return new Problem("about:blank", title, status, detail, code, outcome);
    }

    public Problem withoutOutcome() {
        return new Problem(type, title, status, detail, code, null);
    }

    /** GET and HEAD change nothing, so their problems carry no outcome. */
    public static boolean isRead(String httpMethod) {
        return "GET".equals(httpMethod) || "HEAD".equals(httpMethod);
    }
}
