package ledgerline.harness;

/** How an error reads in a printed line: one without a message is named by its class alone, never "null". */
public final class ErrorText {

    private ErrorText() {}

    public static String message(Throwable error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    public static String withClass(Throwable error) {
        String name = error.getClass().getSimpleName();
        return error.getMessage() == null ? name : name + ": " + error.getMessage();
    }
}
