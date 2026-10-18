package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The ledger's problem+json mappings (FR-1.2, FR-1.6, FR-1.17): a rejected entry, and an exhausted
 * concurrency budget answered as {@code 503 concurrency_conflict} with {@code Retry-After: 1}.
 *
 * <p>The handlers return the {@link ProblemDetail} itself and set any extra header on the response,
 * rather than returning a {@code ResponseEntity}: the idempotency filter buffers mutating requests,
 * and the header-copying path of {@code HttpEntityMethodProcessor} trips over the buffer's
 * representation of a cleared header. Returning the body directly takes the path every other
 * handler in the application takes.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class LedgerExceptionHandler {

    @ExceptionHandler(LedgerRejectionException.class)
    public ProblemDetail rejected(LedgerRejectionException failure, HttpServletRequest request) {
        return ApiProblem.of(failure.status(), failure.code(), failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(ConcurrencyConflictException.class)
    public ProblemDetail concurrencyConflict(ConcurrencyConflictException failure, HttpServletRequest request,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        return ApiProblem.of(HttpStatus.SERVICE_UNAVAILABLE, "concurrency_conflict", failure.getMessage(),
                requestId(request));
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
