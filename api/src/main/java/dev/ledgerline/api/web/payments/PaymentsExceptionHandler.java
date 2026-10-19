package dev.ledgerline.api.web.payments;

import dev.ledgerline.api.payments.PaymentException;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The payments problem+json mappings (FR-1.10, FR-1.11, FR-1.15): {@code test_mode_only},
 * {@code invalid_state_transition} (with the current state and the allowed actions),
 * {@code refund_exceeds_captured} and {@code insufficient_funds}.
 *
 * <p>Like the ledger's advice, the handlers return the {@link ProblemDetail} directly: the
 * idempotency filter buffers mutating requests, and the header-copying path trips over the buffer's
 * representation of a cleared header.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class PaymentsExceptionHandler {

    @ExceptionHandler(PaymentException.class)
    public ProblemDetail payment(PaymentException failure, HttpServletRequest request) {
        return switch (failure.kind()) {
            case TEST_MODE_ONLY -> ApiProblem.of(HttpStatus.BAD_REQUEST, "test_mode_only", failure.getMessage(),
                    requestId(request));
            case INVALID_STATE_TRANSITION -> {
                ProblemDetail problem = ApiProblem.of(HttpStatus.CONFLICT, "invalid_state_transition",
                        failure.getMessage(), requestId(request));
                problem.setProperty("current_state", failure.currentState());
                problem.setProperty("allowed_actions", failure.allowedActions());
                yield problem;
            }
            case REFUND_EXCEEDS_CAPTURED -> ApiProblem.of(HttpStatus.UNPROCESSABLE_CONTENT,
                    "refund_exceeds_captured", failure.getMessage(), requestId(request));
            case INSUFFICIENT_FUNDS -> ApiProblem.of(HttpStatus.UNPROCESSABLE_CONTENT, "insufficient_funds",
                    failure.getMessage(), requestId(request));
            case INVALID_REQUEST -> ApiProblem.of(HttpStatus.BAD_REQUEST, "invalid_request", failure.getMessage(),
                    requestId(request));
        };
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
