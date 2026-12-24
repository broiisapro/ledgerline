package dev.ledgerline.api.web;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPatternParser;
import org.springframework.http.server.PathContainer;

/**
 * Every {@code /v1} and {@code /auth} path that no controller handles yet answers with a 501
 * problem+json document, so the contract's shape is exercised from the first commit instead of
 * returning a Tomcat error page.
 *
 * <p>Spring resolves more specific mappings first, so a real controller for a path takes over as
 * soon as a workstream adds it; this class is the fallback, not an override. It is removed once
 * every path in the contract has an implementation.
 *
 * <p>A method the path never declares is a different case: RFC 9110 requires {@code 405 Method Not
 * Allowed}, and a catch-all mapping would otherwise turn an unpublished method (say {@code PUT
 * /auth/login}) into a 501 server error. The fallback asks the MVC mapping registry whether another
 * mapping matches the same path with a concrete method; if so it answers 405 instead. The registry
 * is looked up lazily to avoid a controller-to-handler-mapping construction cycle.
 *
 * <p>A request that announces JSON and sends none is the client's mistake whether or not the
 * operation exists yet, so it gets the {@code 400} every implemented operation gives it.
 */
@RestController
public class NotImplementedController {

    private static final Logger LOG = LoggerFactory.getLogger(NotImplementedController.class);
    private static final PathPatternParser PATTERNS = PathPatternParser.defaultInstance;
    private static final String METHOD_NOT_ALLOWED = "method_not_allowed";

    private final ObjectProvider<RequestMappingHandlerMapping> handlerMappings;

    public NotImplementedController(@Qualifier("requestMappingHandlerMapping")
            ObjectProvider<RequestMappingHandlerMapping> handlerMappings) {
        this.handlerMappings = handlerMappings;
    }

    @RequestMapping(value = {"/v1/**", "/auth/**"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProblemDetail> notImplemented(HttpServletRequest request) throws IOException {
        String requestId = String.valueOf(request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE));
        if (handledForAnotherMethod(request)) {
            ProblemDetail problem = ApiProblem.of(HttpStatus.METHOD_NOT_ALLOWED, METHOD_NOT_ALLOWED,
                    request.getMethod() + " is not allowed on " + request.getRequestURI() + ".",
                    requestId);
            return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem);
        }
        if (isJsonWithoutABody(request)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(ApiProblem.of(HttpStatus.BAD_REQUEST, "invalid_request",
                            "The request announces a JSON body but does not contain one.", requestId));
        }
        LOG.info("not implemented: {} {}", request.getMethod(), request.getRequestURI());
        ProblemDetail problem = ApiProblem.of(HttpStatus.NOT_IMPLEMENTED, "not_implemented",
                request.getMethod() + " " + request.getRequestURI() + " is not implemented yet.",
                requestId);
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static boolean isJsonWithoutABody(HttpServletRequest request) throws IOException {
        String contentType = request.getContentType();
        return contentType != null && contentType.startsWith(MediaType.APPLICATION_JSON_VALUE)
                && new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8).isBlank();
    }

    /**
     * True when some controller mapping covers this path but not this HTTP method. Mappings without
     * a method condition are skipped — the fallback itself is one, and so are framework handlers
     * that already answer every method.
     */
    private boolean handledForAnotherMethod(HttpServletRequest request) {
        RequestMappingHandlerMapping mappings = handlerMappings.getIfAvailable();
        if (mappings == null) {
            return false;
        }
        String method = request.getMethod();
        String path = request.getRequestURI().substring(request.getContextPath().length());
        PathContainer container = PathContainer.parsePath(path);
        for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
            if (info.getMethodsCondition().getMethods().isEmpty()
                    || info.getMethodsCondition().getMethods().stream().anyMatch(allowed -> allowed.name().equals(method))) {
                continue;
            }
            if (info.getPatternValues().stream().anyMatch(pattern -> PATTERNS.parse(pattern).matches(container))) {
                return true;
            }
        }
        return false;
    }
}
