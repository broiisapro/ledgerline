package dev.ledgerline.api.auth;

import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;

/**
 * The two denial shapes the security chain can produce, in problem+json: a missing or invalid CSRF
 * token on a session-authenticated mutating request is {@code 403 csrf_token_invalid}, and a
 * request authenticated with a credential that cannot use the endpoint (a bearer key on a
 * session-only path) reads as a missing session, {@code 401 unauthenticated}.
 */
final class ProblemAccessDeniedHandler implements AccessDeniedHandler {

    private final ProblemResponses problems;

    ProblemAccessDeniedHandler(ProblemResponses problems) {
        this.problems = problems;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException failure)
            throws IOException {
        String requestId = requestId(request);
        if (failure instanceof InvalidCsrfTokenException || failure instanceof MissingCsrfTokenException) {
            problems.csrfTokenInvalid(response, requestId);
        } else {
            problems.unauthenticated(response, requestId);
        }
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
