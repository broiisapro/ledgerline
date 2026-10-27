package dev.ledgerline.api.idempotency;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A request body that is empty, a single newline or spaces is "no JSON body", not a server fault
 * (FR-1.18). The idempotency filter fingerprints every mutating {@code /v1} request before the
 * controller sees it; the canonicaliser used to throw on Jackson's {@code MissingNode} for a
 * whitespace-only body, so two endpoints answered 500 before their own validation could run.
 *
 * <p>The operation list is read from {@code openapi/ledgerline.yaml} rather than maintained by
 * hand, so a mutating operation added to the contract is exercised here without an edit. Every
 * documented mutating operation that takes an {@code application/json} body is sent the three blank
 * bodies and must answer a problem document in the 4xx range; a body is required by the contract
 * for most of them, and those must answer the normal {@code 400 invalid_request}. The replay test
 * covers every operation the filter wraps: the first blank answer is stored under the key, the same
 * body replays byte-for-byte with {@code Idempotent-Replayed: true}, and a real body under that key
 * is {@code 422 idempotency_key_reused}. The four {@code @IdempotencyManaged} handlers (payment
 * confirm, refunds, payouts, reconciliation) own their transactions and store their own responses
 * (decision K12), so a body that fails before the handler runs leaves no completed claim: the same
 * request is served again with the same problem document, which is what the test asserts for them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // demo mode is what makes the documented /sim-control operations exist, so the sweep can
        // exercise them instead of their 404 fallback
        "ledgerline.sim.enabled=true",
        // keep this extra application context cheap on the shared Testcontainers database
        "spring.datasource.hikari.maximum-pool-size=2"
})
class BlankBodyIT extends PostgresIT {

    private static final String VERSION = "2027-02-01";
    private static final List<String> BLANK_BODIES = List.of("", "\n", "  ");
    private static final String REAL_BODY = "{\"amount_minor\":1,\"currency\":\"CAD\"}";
    private static final String ID = "00000000000000000000000000";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    private final HttpClient bearerClient = HttpClient.newHttpClient();

    @Test
    void everyMutatingOperationWithAJsonBodyAnswersABlankBodyWithAClientError() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        Session session = login(merchant);

        List<Operation> operations = documentedOperations();
        assertFalse(operations.isEmpty(), "the contract must document mutating JSON operations");

        for (Operation operation : operations) {
            for (String body : BLANK_BODIES) {
                HttpResponse<byte[]> response = send(operation, body, newKey(), merchant, session);
                String label = operation + " body=" + printable(body);

                assertTrue(response.statusCode() >= 400 && response.statusCode() < 500,
                        label + " must be a client error, was " + response.statusCode() + ": "
                                + text(response));
                assertProblem(response, label);
                if (operation.bodyRequired()) {
                    assertEquals(HttpStatus.BAD_REQUEST.value(), response.statusCode(),
                            label + " must be the controller's normal 400: " + text(response));
                    assertEquals("invalid_request", problem(response).get("code").stringValue(), label);
                }
            }
        }
    }

    @Test
    void aBlankBodyIsStoredAndReplayedWhileARealBodyUnderTheKeyIsRejected() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        Session session = login(merchant);

        for (Operation operation : documentedOperations()) {
            if (!operation.idempotent()) {
                // /auth/login and /sim-control are outside the filter; PUT /v1/payout_schedule is
                // declared with the header but is an upsert the filter does not wrap (Epic 04)
                continue;
            }
            String key = newKey();

            HttpResponse<byte[]> first = send(operation, "", key, merchant, session);
            assertTrue(first.statusCode() >= 400 && first.statusCode() < 500,
                    operation + " must answer its normal client error: " + text(first));

            HttpResponse<byte[]> replay = send(operation, "", key, merchant, session);
            assertEquals(first.statusCode(), replay.statusCode(), operation + " replay status");
            if (operation.managed()) {
                // A managed handler owns its transactions and stores its own response; a body that
                // fails before the handler runs leaves no completed claim to replay (decision K12),
                // so the same request is served again with the same problem document (only the
                // per-request request_id differs). The blank body is still a clean 400, never a 500.
                for (String field : List.of("type", "title", "code", "detail")) {
                    assertEquals(problem(first).get(field).stringValue(),
                            problem(replay).get(field).stringValue(),
                            operation + " managed replay " + field);
                }
            } else {
                assertEquals(text(first), text(replay), operation + " replay body");
                assertEquals("true", replay.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null),
                        operation + " must mark the replay");

                // a whitespace-only body is the same absence of a body, so it replays too
                HttpResponse<byte[]> whitespaceReplay = send(operation, "\n", key, merchant, session);
                assertEquals(first.statusCode(), whitespaceReplay.statusCode(), operation + " whitespace replay");
                assertEquals("true",
                        whitespaceReplay.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null),
                        operation + " whitespace replay must be marked");

                HttpResponse<byte[]> different = send(operation, REAL_BODY, key, merchant, session);
                assertEquals(HttpStatus.UNPROCESSABLE_ENTITY.value(), different.statusCode(),
                        operation + " must reject a different body under the same key: " + text(different));
                assertEquals("idempotency_key_reused", problem(different).get("code").stringValue(),
                        operation.toString());
            }
        }
    }

    private HttpResponse<byte[]> send(Operation operation, String body, String key,
            AuthTestSupport.NewMerchant merchant, Session session) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base() + operation.path()))
                .header("Content-Type", "application/json")
                .header("Ledgerline-Version", VERSION)
                .method(operation.method(), HttpRequest.BodyPublishers.ofString(body, UTF_8));
        if (operation.auth() == Auth.BEARER) {
            request.header("Authorization", merchant.authorization());
        } else if (operation.auth() == Auth.SESSION) {
            request.header("X-CSRF-Token", session.csrfToken());
        }
        if (operation.path().startsWith("/v1/")) {
            request.header(IdempotencyFilter.KEY_HEADER, key);
        }
        HttpClient client = operation.auth() == Auth.SESSION ? session.client() : bearerClient;
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private Session login(AuthTestSupport.NewMerchant merchant) throws IOException, InterruptedException {
        CookieManager cookies = new CookieManager();
        cookies.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String credentials = "{\"email\":\"" + merchant.email() + "\",\"password\":\""
                + merchant.password() + "\"}";

        HttpResponse<String> login = client.send(HttpRequest.newBuilder(URI.create(base() + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(credentials, UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpStatus.OK.value(), login.statusCode(), "login: " + login.body());

        HttpResponse<String> me = client.send(HttpRequest.newBuilder(URI.create(base() + "/auth/me"))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpStatus.OK.value(), me.statusCode(), "me: " + me.body());
        String csrf = me.headers().firstValue("X-CSRF-Token").orElse(null);
        assertNotNull(csrf, "GET /auth/me must materialize the CSRF token");
        return new Session(client, csrf);
    }

    private void assertProblem(HttpResponse<byte[]> response, String label) {
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertTrue(contentType.startsWith("application/problem+json"),
                label + " must answer problem+json, was " + contentType);
        JsonNode problem = problem(response);
        assertEquals(response.statusCode(), problem.get("status").intValue(), label + " status field");
        assertFalse(problem.get("type").stringValue().isBlank(), label + " type");
        assertFalse(problem.get("title").stringValue().isBlank(), label + " title");
        assertFalse(problem.get("code").stringValue().isBlank(), label + " code");
        assertFalse(problem.get("detail").stringValue().isBlank(), label + " detail");
        assertFalse(problem.get("request_id").stringValue().isBlank(), label + " request_id");
    }

    private static JsonNode problem(HttpResponse<byte[]> response) {
        return JSON.readTree(text(response));
    }

    private static String text(HttpResponse<byte[]> response) {
        return new String(response.body(), UTF_8);
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private static String newKey() {
        return "ik_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String printable(String body) {
        return switch (body) {
            case "" -> "<empty>";
            case "\n" -> "<newline>";
            default -> "<spaces>";
        };
    }

    @SuppressWarnings("unchecked")
    private List<Operation> documentedOperations() throws IOException {
        Map<String, Object> document;
        try (InputStream spec = Files.newInputStream(ContractValidation.specificationPath())) {
            document = new Yaml().load(spec);
        }
        Map<String, Object> paths = (Map<String, Object>) document.get("paths");
        List<Operation> operations = new ArrayList<>();
        paths.forEach((path, rawItem) -> {
            if (!(rawItem instanceof Map<?, ?> item)) {
                return;
            }
            item.forEach((method, rawOperation) -> {
                String verb = String.valueOf(method).toUpperCase(Locale.ROOT);
                if (!List.of("POST", "PUT", "PATCH").contains(verb)
                        || !(rawOperation instanceof Map<?, ?> operation)) {
                    return;
                }
                if (!(operation.get("requestBody") instanceof Map<?, ?> requestBody)
                        || !(requestBody.get("content") instanceof Map<?, ?> content)
                        || !content.containsKey("application/json")) {
                    return;
                }
                boolean required = Boolean.TRUE.equals(requestBody.get("required"));
                Auth auth = authOf(operation.get("security"));
                String concrete = path.replaceAll("\\{[^}]+}", idFor(path));
                operations.add(new Operation(verb, concrete, path, required, auth,
                        concrete.startsWith("/v1/") && List.of("POST", "PATCH").contains(verb),
                        isManaged(verb, concrete)));
            });
        });
        operations.sort(Comparator.comparing(Operation::path).thenComparing(Operation::method));
        return List.copyOf(operations);
    }

    /** Whether the handler opts out of the filter's transaction and stores its own response. */
    private boolean isManaged(String method, String path) {
        try {
            HandlerExecutionChain chain = handlerMapping.getHandler(new MockHttpServletRequest(method, path));
            if (chain != null && chain.getHandler() instanceof HandlerMethod handler) {
                return handler.hasMethodAnnotation(IdempotencyManaged.class)
                        || handler.getBeanType().isAnnotationPresent(IdempotencyManaged.class);
            }
        } catch (Exception noHandler) {
            return false;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Auth authOf(Object rawSecurity) {
        if (rawSecurity instanceof List<?> alternatives && !alternatives.isEmpty()) {
            List<Map<String, Object>> requirements = (List<Map<String, Object>>) alternatives;
            if (requirements.stream().anyMatch(requirement -> requirement.containsKey("bearerApiKey"))) {
                return Auth.BEARER;
            }
            return Auth.SESSION;
        }
        return Auth.NONE;
    }

    private static String idFor(String path) {
        if (path.contains("payment_intents")) {
            return "pi_" + ID;
        }
        if (path.contains("holds")) {
            return "hl_" + ID;
        }
        if (path.contains("webhook_endpoints")) {
            return "whe_" + ID;
        }
        if (path.contains("entries")) {
            return "je_" + ID;
        }
        return ID;
    }

    private enum Auth {
        BEARER, SESSION, NONE
    }

    /** One documented mutating operation with a JSON body. */
    private record Operation(String method, String path, String template, boolean bodyRequired, Auth auth,
            boolean idempotent, boolean managed) {

        @Override
        public String toString() {
            return method + " " + template;
        }
    }

    private record Session(HttpClient client, String csrfToken) {
    }
}
