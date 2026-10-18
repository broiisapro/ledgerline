package dev.ledgerline.api.auth;

import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/**
 * Answers {@code 401 unauthenticated} in problem+json when a {@code /v1} request arrives without a
 * usable credential (missing, unknown or revoked key).
 *
 * <p>It runs inside the security chain after {@code RequestIdFilter}, so the response carries the
 * same {@code request_id} as the log lines for the request.
 */
final class ProblemAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ProblemResponses problems;

    ProblemAuthenticationEntryPoint(ProblemResponses problems) {
        this.problems = problems;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException authException) throws IOException {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        problems.unauthenticated(response, requestId == null ? "req_unavailable" : requestId.toString());
    }
}
