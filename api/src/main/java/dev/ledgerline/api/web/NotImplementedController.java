package dev.ledgerline.api.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Every {@code /v1} and {@code /auth} path that no controller handles yet answers with a 501
 * problem+json document, so the contract's shape is exercised from the first commit instead of
 * returning a Tomcat error page.
 *
 * <p>Spring resolves more specific mappings first, so a real controller for a path takes over as
 * soon as a workstream adds it; this class is the fallback, not an override. It is removed once
 * every path in the contract has an implementation.
 */
@RestController
public class NotImplementedController {

    private static final Logger LOG = LoggerFactory.getLogger(NotImplementedController.class);

    @RequestMapping(value = {"/v1/**", "/auth/**"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProblemDetail> notImplemented(HttpServletRequest request) {
        String requestId = String.valueOf(request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE));
        LOG.info("not implemented: {} {}", request.getMethod(), request.getRequestURI());
        ProblemDetail problem = ApiProblem.of(HttpStatus.NOT_IMPLEMENTED, "not_implemented",
                request.getMethod() + " " + request.getRequestURI() + " is not implemented yet.",
                requestId);
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
