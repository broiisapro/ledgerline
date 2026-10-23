package dev.ledgerline.api.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.apache.tomcat.util.http.InvalidParameterException;

/**
 * Turns exceptions into RFC 9457 problem+json documents (FR-1.22). Anything a controller throws is
 * answered with the same five fields plus the request id, so a client never has to parse a stack
 * trace or an HTML error page.
 *
 * <p>The framework's own client-error exceptions are mapped explicitly. Without them the last
 * handler below would turn every unsupported media type, bad parameter type or missing header into
 * a 500, which is both wrong and indistinguishable from a real server fault in monitoring and in
 * fuzzing (FR-1.27).
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String INVALID_REQUEST = "invalid_request";
    private static final String NOT_FOUND = "not_found";
    private static final String NOT_IMPLEMENTED = "not_implemented";
    private static final String METHOD_NOT_ALLOWED = "method_not_allowed";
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

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class,
            MissingRequestHeaderException.class, HandlerMethodValidationException.class})
    public ProblemDetail invalidParameter(Exception failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.BAD_REQUEST, INVALID_REQUEST, failure.getMessage(), requestId(request));
    }

    /**
     * Tomcat reports a malformed query string (bad percent-encoding, an empty parameter name other
     * than one it can chunk) as this exception when a handler first reads a parameter. It is a
     * client error, not a server fault (FR-1.27).
     */
    @ExceptionHandler(InvalidParameterException.class)
    public ProblemDetail malformedQueryString(InvalidParameterException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.BAD_REQUEST, INVALID_REQUEST,
                "The query string is malformed: " + failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(MultipartException.class)
    public ProblemDetail malformedMultipart(MultipartException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.BAD_REQUEST, INVALID_REQUEST,
                "The multipart request is malformed: " + failure.getMessage(), requestId(request));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ProblemDetail unsupportedMediaType(HttpMediaTypeNotSupportedException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.UNSUPPORTED_MEDIA_TYPE, INVALID_REQUEST,
                "Content-Type " + failure.getContentType() + " is not supported; send application/json.",
                requestId(request));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ProblemDetail notAcceptable(HttpMediaTypeNotAcceptableException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.NOT_ACCEPTABLE, INVALID_REQUEST,
                "None of the requested media types can be produced; accept application/json or "
                        + "application/problem+json.",
                requestId(request));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ProblemDetail methodNotAllowed(HttpRequestMethodNotSupportedException failure, HttpServletRequest request) {
        return ApiProblem.of(HttpStatus.METHOD_NOT_ALLOWED, METHOD_NOT_ALLOWED, failure.getMessage(),
                requestId(request));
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
