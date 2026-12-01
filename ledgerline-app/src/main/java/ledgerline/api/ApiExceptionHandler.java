package ledgerline.api;

import ledgerline.problem.Problem;
import ledgerline.transfer.PostingFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps every failure to an RFC 9457 problem with {@code code} and, for writes, {@code outcome}.
 * Errors before COMMIT are definite ({@code not_applied}); errors at or after it are {@code unknown}.
 */
@RestControllerAdvice
@Profile("api")
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final String RETRY_AFTER_SECONDS = "1";

    @ExceptionHandler(ApiProblem.class)
    ResponseEntity<Object> apiProblem(ApiProblem e) {
        return respond(e.toProblem(), new HttpHeaders());
    }

    @ExceptionHandler(PostingFailure.class)
    ResponseEntity<Object> postingFailure(PostingFailure e) {
        return switch (e.kind()) {
            case NOT_APPLIED -> unavailable("UNAVAILABLE", "The transfer was not applied; retry with the same key",
                    Problem.NOT_APPLIED);
            case KEY_IN_FLIGHT -> unavailable("KEY_IN_FLIGHT",
                    "Another request with this Idempotency-Key is still running; retry with the same key",
                    Problem.UNKNOWN);
            case UNKNOWN -> internal(e);
        };
    }

    @ExceptionHandler({CannotGetJdbcConnectionException.class, CannotCreateTransactionException.class,
            TransientDataAccessException.class})
    ResponseEntity<Object> databaseUnavailable(Exception e) {
        return unavailable("UNAVAILABLE", "The database is unavailable; retry", Problem.NOT_APPLIED);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception e) {
        return internal(e);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        return respond(Problem.of(400, "Bad Request", RequestRules.VALIDATION_FAILED,
                "The request body is not valid JSON for this endpoint", Problem.NOT_APPLIED), new HttpHeaders());
    }

    /** Spring MVC's own errors (405, 415, unknown path) get the same problem shape. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        HttpStatus status = HttpStatus.valueOf(statusCode.value());
        String code = status == HttpStatus.BAD_REQUEST ? RequestRules.VALIDATION_FAILED : status.name();
        return respond(Problem.of(status.value(), status.getReasonPhrase(), code, ex.getMessage(),
                Problem.NOT_APPLIED), headers);
    }

    private static ResponseEntity<Object> unavailable(String code, String detail, String outcome) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        return respond(Problem.of(503, "Service Unavailable", code, detail, outcome), headers);
    }

    private static ResponseEntity<Object> internal(Exception e) {
        LOG.error("Request failed with an unknown outcome", e);
        return respond(Problem.of(500, "Internal Server Error", "INTERNAL",
                "The outcome is unknown; retry with the same key", Problem.UNKNOWN), new HttpHeaders());
    }

    private static ResponseEntity<Object> respond(Problem problem, HttpHeaders headers) {
        return ResponseEntity.status(problem.status())
                .headers(headers)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(isRead() ? problem.withoutOutcome() : problem);
    }

    private static boolean isRead() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && Problem.isRead(attributes.getRequest().getMethod());
    }
}
