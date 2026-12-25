package dev.ledgerline.api.auth;

import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes a problem+json document from inside a servlet filter, where Spring MVC's message
 * converters are not available yet (the authentication filter rejects a request before it reaches
 * a controller). Uses the application's configured {@link ObjectMapper}, whose problem+json mixin
 * flattens {@link ProblemDetail#getProperties()} into the document, so the filter's responses have
 * exactly the shape {@link ApiProblem} defines.
 */
final class ProblemResponses {

    private final ObjectMapper json;

    ProblemResponses(ObjectMapper json) {
        this.json = json;
    }

    void write(HttpServletResponse response, ProblemDetail problem) throws IOException {
        response.setStatus(problem.getStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), problem);
    }

    void unauthenticated(HttpServletResponse response, String requestId) throws IOException {
        write(response, ApiProblem.of(HttpStatus.UNAUTHORIZED, "unauthenticated",
                "The bearer key is missing, revoked or unknown.", requestId));
    }

    void csrfTokenInvalid(HttpServletResponse response, String requestId) throws IOException {
        write(response, ApiProblem.of(HttpStatus.FORBIDDEN, "csrf_token_invalid",
                "Session-authenticated mutating requests must send the X-CSRF-Token header from GET /auth/me.",
                requestId));
    }

    void rateLimited(HttpServletResponse response, ApiKeyRateLimiter.Decision decision, String requestId)
            throws IOException {
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
        write(response, ApiProblem.of(HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                "This API key may send " + decision.limit().perSecond() + " requests per second; retry in "
                        + decision.retryAfterSeconds() + " s.", requestId));
    }

    void unknownApiVersion(HttpServletResponse response, String requested, String requestId) throws IOException {
        String supported = ApiVersion.published().map(ApiVersion::value).collect(Collectors.joining(" and "));
        write(response, ApiProblem.of(HttpStatus.BAD_REQUEST, "unknown_api_version",
                "Unknown Ledgerline-Version `" + requested + "`; supported versions are " + supported + ".",
                requestId));
    }
}
