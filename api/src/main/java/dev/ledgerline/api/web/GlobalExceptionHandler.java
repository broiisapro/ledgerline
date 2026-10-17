package dev.ledgerline.api.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Turns exceptions into RFC 9457 problem+json documents (FR-1.22). Anything a controller throws is
 * answered with the same five fields plus the request id, so a client never has to parse a stack
 * trace or an HTML error page.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String INVALID_REQUEST = "invalid_request";
    private static final String NOT_FOUND = "not_found";
    private static final String NOT_IMPLEMENTED = "not_implemented";
    private static final String INTERNAL_ERROR = "internal_error";

    @ExceptionHandler(UnsupportedOperationException.class)
    public ProblemDetail notImplemented(UnsupportedOperationException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.NOT_IMPLEMENTED, NOT_IMPLEMENTED, failure.getMessage(), requestId(request));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            IllegalArgumentException.class})
    public ProblemDetail invalidRequest(Exception failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.BAD_REQUEST, INVALID_REQUEST, failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ProblemDetail notFound(NoResourceFoundException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.NOT_FOUND, NOT_FOUND, "No such resource: " + failure.getResourcePath(),
                requestId(request));
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail internalError(Exception failure, HttpServletRequest request) {
        String requestId = requestId(request);
        LOG.error("unhandled failure request_id={} path={}", requestId, request.getRequestURI(), failure);
        return ApiProblem.of(HttpStatus.INTERNAL_SERVER_ERROR, INTERNAL_ERROR,
                "The request could not be completed. Quote request_id " + requestId + " when reporting it.",
                requestId);
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
