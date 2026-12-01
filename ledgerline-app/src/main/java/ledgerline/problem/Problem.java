package ledgerline.problem;

/**
 * An RFC 9457 problem body with the two Ledgerline extension fields. {@code outcome} tells the
 * client whether the request may have been applied: {@code not_applied} or {@code unknown}.
 */
public record Problem(String type, String title, int status, String detail, String code, String outcome) {

    public static final String NOT_APPLIED = "not_applied";
    public static final String UNKNOWN = "unknown";

    public static Problem of(int status, String title, String code, String detail, String outcome) {
        return new Problem("about:blank", title, status, detail, code, outcome);
    }
}
