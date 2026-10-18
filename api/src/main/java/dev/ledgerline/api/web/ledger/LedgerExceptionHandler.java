package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.FxException;
import dev.ledgerline.api.ledger.HoldException;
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

    @ExceptionHandler(HoldException.class)
    public ProblemDetail hold(HoldException failure, HttpServletRequest request) {
        if (failure.kind() == HoldException.Kind.ENTRY_REJECTED) {
            LedgerRejectionException rejection = LedgerRejections.rejection(failure.rejectionCode(),
                    failure.getMessage());
            return ApiProblem.of(rejection.status(), rejection.code(), rejection.getMessage(), requestId(request));
        }
        return switch (failure.kind()) {
            case NOT_FOUND -> ApiProblem.of(HttpStatus.NOT_FOUND, "not_found", failure.getMessage(),
                    requestId(request));
            case NOT_ACTIVE -> ApiProblem.of(HttpStatus.CONFLICT, "invalid_state_transition", failure.getMessage(),
                    requestId(request));
            case AMOUNT_EXCEEDS_HELD -> ApiProblem.of(HttpStatus.UNPROCESSABLE_CONTENT, "invalid_request",
                    failure.getMessage(), requestId(request));
            case ENTRY_REJECTED -> throw new IllegalStateException("handled above");
        };
    }

    @ExceptionHandler(FxException.class)
    public ProblemDetail fx(FxException failure, HttpServletRequest request) {
        if (failure.kind() == FxException.Kind.ENTRY_REJECTED) {
            LedgerRejectionException rejection = LedgerRejections.rejection(failure.rejectionCode(),
                    failure.getMessage());
            return ApiProblem.of(rejection.status(), rejection.code(), rejection.getMessage(), requestId(request));
        }
        return switch (failure.kind()) {
            case NOT_FOUND -> ApiProblem.of(HttpStatus.NOT_FOUND, "not_found", failure.getMessage(),
                    requestId(request));
            case EXPIRED -> ApiProblem.of(HttpStatus.UNPROCESSABLE_CONTENT, "quote_expired", failure.getMessage(),
                    requestId(request));
            case USED -> ApiProblem.of(HttpStatus.CONFLICT, "quote_used", failure.getMessage(), requestId(request));
            case ENTRY_REJECTED -> throw new IllegalStateException("handled above");
        };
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
