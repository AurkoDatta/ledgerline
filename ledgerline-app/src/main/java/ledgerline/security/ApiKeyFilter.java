package ledgerline.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import ledgerline.problem.Problem;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Requires {@code X-Api-Key} on every /v1 request. Both sides are hashed before the constant-time
 * comparison so neither the content nor the length of the key leaks through timing.
 */
@Component
@Profile("api")
class ApiKeyFilter extends OncePerRequestFilter {

    static final String HEADER = "X-Api-Key";
    private static final String PROTECTED_PREFIX = "/v1/";

    private final byte[] expectedDigest;
    private final byte[] unauthorizedBody;

    ApiKeyFilter(@Value("${ledgerline.api-key:}") String apiKey, JsonMapper json) {
        if (apiKey.isBlank()) {
            throw new IllegalStateException("LEDGERLINE_API_KEY must be set for the api role");
        }
        this.expectedDigest = sha256(apiKey);
        this.unauthorizedBody = json.writeValueAsBytes(Problem.of(401, "Unauthorized", "UNAUTHORIZED",
                "A valid " + HEADER + " header is required", Problem.NOT_APPLIED));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PROTECTED_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String presented = request.getHeader(HEADER);
        if (presented != null && MessageDigest.isEqual(expectedDigest, sha256(presented))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(401);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getOutputStream().write(unauthorizedBody);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
