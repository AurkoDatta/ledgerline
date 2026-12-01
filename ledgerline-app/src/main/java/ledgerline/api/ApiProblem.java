package ledgerline.api;

import ledgerline.problem.Problem;

/** A definite client error: nothing was applied. Turned into a problem response by the handler. */
public class ApiProblem extends RuntimeException {

    private final int status;
    private final String title;
    private final String code;

    public ApiProblem(int status, String title, String code, String detail) {
        super(detail);
        this.status = status;
        this.title = title;
        this.code = code;
    }

    public static ApiProblem badRequest(String code, String detail) {
        return new ApiProblem(400, "Bad Request", code, detail);
    }

    public static ApiProblem notFound(String code, String detail) {
        return new ApiProblem(404, "Not Found", code, detail);
    }

    public static ApiProblem conflict(String code, String detail) {
        return new ApiProblem(409, "Conflict", code, detail);
    }

    public Problem toProblem() {
        return Problem.of(status, title, code, getMessage(), Problem.NOT_APPLIED);
    }
}
