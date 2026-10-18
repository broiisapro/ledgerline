package dev.ledgerline.api.web.payouts;

import dev.ledgerline.api.payouts.PayoutException;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps {@link PayoutException} to the contract's problem+json shape (FR-1.22). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class PayoutExceptionHandler {

    @ExceptionHandler(PayoutException.class)
    public ProblemDetail payout(PayoutException failure, HttpServletRequest request) {
        return ApiProblem.of(failure.status(), failure.code(), failure.getMessage(), requestId(request));
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
