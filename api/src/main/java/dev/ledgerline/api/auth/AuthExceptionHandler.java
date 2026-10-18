package dev.ledgerline.api.auth;

import dev.ledgerline.api.versioning.UnknownApiVersionException;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The problem+json mappings that belong to authentication and tenant scoping: {@code 404} for
 * another merchant's object, {@code 401} when code on a public path needs a merchant, and
 * {@code 400} for an unknown API version.
 *
 * <p>Ordered first so its specific mappings win over the generic catch-all in
 * {@code GlobalExceptionHandler}; the ledger's own mappings (issue #25) can be ordered alongside.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AuthExceptionHandler {

    @ExceptionHandler(NotFoundException.class)
    public ProblemDetail notFound(NotFoundException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.NOT_FOUND, "not_found", failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    public ProblemDetail invalidCredentials(InvalidCredentialsException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.UNAUTHORIZED, "invalid_credentials", failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(InvalidStateTransitionException.class)
    public ProblemDetail invalidStateTransition(InvalidStateTransitionException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.CONFLICT, "invalid_state_transition", failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(AuthenticationCredentialsNotFoundException.class)
    public ProblemDetail unauthenticated(AuthenticationCredentialsNotFoundException failure,
            HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.UNAUTHORIZED, "unauthenticated", failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(UnknownApiVersionException.class)
    public ProblemDetail unknownApiVersion(UnknownApiVersionException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.BAD_REQUEST, "unknown_api_version", failure.getMessage(), requestId(request));
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
