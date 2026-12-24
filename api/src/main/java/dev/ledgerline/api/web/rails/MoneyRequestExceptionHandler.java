package dev.ledgerline.api.web.rails;

import dev.ledgerline.api.rails.MoneyRequestException;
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

/** Maps {@link MoneyRequestException} to the contract's problem documents. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
public class MoneyRequestExceptionHandler {

    @ExceptionHandler(MoneyRequestException.class)
    public ProblemDetail moneyRequest(MoneyRequestException failure, HttpServletRequest request,
            HttpServletResponse response) {
        return switch (failure.kind()) {
            case INVALID_REQUEST -> problem(HttpStatus.BAD_REQUEST, "invalid_request", failure, request);
            case INVALID_STATE_TRANSITION -> {
                ProblemDetail problem = problem(HttpStatus.CONFLICT, "invalid_state_transition", failure, request);
                problem.setProperty("current_state", failure.currentState());
                problem.setProperty("allowed_actions", failure.allowedActions());
                yield problem;
            }
            case RAIL_UNAVAILABLE -> {
                response.setHeader(HttpHeaders.RETRY_AFTER, "1");
                // the only code the contract has for "try again shortly"; the detail says what happened
                yield problem(HttpStatus.SERVICE_UNAVAILABLE, "concurrency_conflict", failure, request);
            }
        };
    }

    private static ProblemDetail problem(HttpStatus status, String code, MoneyRequestException failure,
            HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return ApiProblem.of(status, code, failure.getMessage(),
                requestId == null ? "req_unavailable" : requestId.toString());
    }
}
