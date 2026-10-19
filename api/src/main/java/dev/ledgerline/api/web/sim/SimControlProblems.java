package dev.ledgerline.api.web.sim;

import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import tools.jackson.databind.ObjectMapper;

/**
 * The two shapes the simulator controls' security chain can produce, in problem+json, written
 * before MVC's message converters are available: no dashboard session is {@code 401
 * unauthenticated}, and a missing or invalid CSRF token on a mutating request is {@code 403
 * csrf_token_invalid}. Bearer keys cannot use these controls, so a bearer request reads as a
 * missing session, exactly like the other session-only paths (decision K14).
 */
final class SimControlProblems implements AuthenticationEntryPoint, AccessDeniedHandler {

    private final ObjectMapper json;

    SimControlProblems(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException failure) throws IOException {
        unauthenticated(response, request);
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException failure)
            throws IOException {
        if (failure instanceof InvalidCsrfTokenException || failure instanceof MissingCsrfTokenException) {
            write(response, ApiProblem.of(HttpStatus.FORBIDDEN, "csrf_token_invalid",
                    "Session-authenticated mutating requests must send the X-CSRF-Token header from GET /auth/me.",
                    requestId(request)));
        } else {
            unauthenticated(response, request);
        }
    }

    private void unauthenticated(HttpServletResponse response, HttpServletRequest request) throws IOException {
        write(response, ApiProblem.of(HttpStatus.UNAUTHORIZED, "unauthenticated",
                "The simulator controls need a dashboard session; sign in and retry.", requestId(request)));
    }

    private void write(HttpServletResponse response, ProblemDetail problem)
            throws IOException {
        response.setStatus(problem.getStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), problem);
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
