package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.web.ApiProblem;
import dev.ledgerline.api.web.NotImplementedController;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The response buffer must survive what MVC itself does to a response before it resolves an
 * exception: {@code DispatcherServlet.processHandlerException} clears {@code Content-Type} and
 * {@code Content-Disposition} with {@code setHeader(name, null)}. A buffer that stored a null in
 * its header list then failed while copying the allowlisted headers into the stored response, so a
 * routine 400 or 404 under the idempotency filter answered 500.
 *
 * <p>The advice below is test-only on purpose: every production handler returns the problem body
 * directly (see {@code LedgerExceptionHandler}), so this is the only place the
 * {@code ResponseEntity<ProblemDetail>} shape is exercised — and the exact shape the contract
 * expects a future handler to be able to use. It also asserts {@link NotImplementedController}'s
 * mutating {@code 501} through the filter.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
@Import(IdempotencyResponseBufferIT.BufferTestConfiguration.class)
class IdempotencyResponseBufferIT extends PostgresIT {

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void anExceptionAdviceReturningAResponseEntityAnswersItsIntendedStatus() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        // amount_minor is required and @Min(1): validation fails before the controller body runs
        String invalidBody = "{\"from_account\":\"acct_missing\",\"to_account\":\"acct_missing_to\","
                + "\"currency\":\"CAD\"}";

        HttpResponse<String> response = post(merchant, "buffer-" + UUID.randomUUID(),
                "/v1/ledger/transfers", invalidBody);

        assertEquals(HttpStatus.BAD_REQUEST.value(), response.statusCode(),
                "the advice's intended 400 must survive the buffer, not become a 500: " + response.body());
        assertTrue(response.body().contains("\"code\":\"invalid_request\""), response.body());
    }

    @Test
    void notImplementedAnswers501OnAMutatingPost() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        HttpResponse<String> response = post(merchant, "buffer-" + UUID.randomUUID(),
                "/v1/does-not-exist", "{}");

        assertEquals(HttpStatus.NOT_IMPLEMENTED.value(), response.statusCode(), response.body());
        assertTrue(response.body().contains("\"code\":\"not_implemented\""), response.body());
    }

    private HttpResponse<String> post(AuthTestSupport.NewMerchant merchant, String key, String path, String content)
            throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", merchant.authorization())
                .header(IdempotencyFilter.KEY_HEADER, key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The test-only advice: an {@code @ExceptionHandler} returning {@code ResponseEntity<ProblemDetail>}. */
    @TestConfiguration(proxyBeanMethods = false)
    static class BufferTestConfiguration {

        @Bean
        ResponseEntityProblemAdvice responseEntityProblemAdvice() {
            return new ResponseEntityProblemAdvice();
        }
    }

    @RestControllerAdvice
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class ResponseEntityProblemAdvice {

        @ExceptionHandler(MethodArgumentNotValidException.class)
        ResponseEntity<ProblemDetail> invalidRequest(MethodArgumentNotValidException failure,
                HttpServletRequest request) {
            String requestId = String.valueOf(request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE));
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(ApiProblem.of(HttpStatus.BAD_REQUEST, "invalid_request", failure.getMessage(), requestId));
        }
    }
}
