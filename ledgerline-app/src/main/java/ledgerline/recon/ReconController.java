package ledgerline.recon;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import ledgerline.api.ApiProblem;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@Profile("api")
@RequestMapping("/v1/reconciliations")
class ReconController {

    static final int MAX_BODY_BYTES = 10 * 1024 * 1024;

    private final ReconService service;
    private final ReconBodies bodies;

    ReconController(ReconService service, JsonMapper json) {
        this.service = service;
        this.bodies = new ReconBodies(json);
    }

    @PostMapping(consumes = "text/csv")
    ResponseEntity<String> run(@RequestParam(name = "valueDate", required = false) String valueDate,
                               HttpServletRequest request) {
        LocalDate date = parseDate(valueDate);
        ReconRun run = service.run(date, readBody(request));
        return ResponseEntity.status(201).contentType(MediaType.APPLICATION_JSON).body(bodies.run(run));
    }

    @GetMapping("/{runId}")
    ResponseEntity<String> get(@PathVariable String runId) {
        return parseUuid(runId)
                .flatMap(service::find)
                .map(run -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(bodies.run(run)))
                .orElseThrow(() -> ApiProblem.notFound("RECONCILIATION_NOT_FOUND", "No reconciliation " + runId));
    }

    private static LocalDate parseDate(String value) {
        if (value == null) {
            throw ApiProblem.badRequest(SettlementCsv.VALIDATION_FAILED, "valueDate is required");
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiProblem.badRequest(SettlementCsv.VALIDATION_FAILED, "valueDate must be an ISO date");
        }
    }

    /**
     * Reads at most the limit plus one byte, so an oversized upload is refused without buffering it all. It does
     * not trust Content-Length: Tomcat drops the connection before the response when it cannot swallow a huge body.
     */
    private static byte[] readBody(HttpServletRequest request) {
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                throw tooLarge();
            }
            return body;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ApiProblem tooLarge() {
        return new ApiProblem(413, "Content Too Large", "PAYLOAD_TOO_LARGE",
                "The settlement file is over " + MAX_BODY_BYTES + " bytes");
    }

    private static java.util.Optional<UUID> parseUuid(String value) {
        try {
            return java.util.Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }
}
