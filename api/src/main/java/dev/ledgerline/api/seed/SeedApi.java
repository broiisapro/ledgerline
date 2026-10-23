package dev.ledgerline.api.seed;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The seed's HTTP client for the running API and the webhook-sink. It drives only the public
 * surfaces: {@code /v1} with a bearer key, {@code /auth/login} plus {@code /sim-control/*} with the
 * demo session, and the sink's {@code /config/secret} and {@code /received}. Every mutating call
 * carries an RFC 8941 token idempotency key (decision K32), because a seed that cannot be retried is
 * not a seed.
 *
 * <p>The client is deliberately small and synchronous: the seed is one-shot, its ordering is the
 * point (a charge must exist before its refund), and the demo's simulated clock makes parallelism
 * meaningless.
 */
final class SeedApi {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final SeedProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient http;

    SeedApi(SeedProperties properties, ObjectMapper mapper) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /** A fresh RFC 8941 token for one mutating request (decision K32). */
    static String idempotencyKey() {
        return "ik_" + UUID.randomUUID().toString().replace("-", "");
    }

    String baseUrl() {
        return properties.apiUrl().replaceAll("/+$", "");
    }

    String sinkUrl() {
        return properties.sinkUrl().replaceAll("/+$", "");
    }

    /** Waits until the API's actuator health says UP, so the seed never races the boot. */
    void waitForApi() {
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        RuntimeException last = null;
        while (System.nanoTime() < deadline) {
            try {
                JsonNode health = get("/actuator/health", null);
                if ("UP".equals(health.path("status").asString())) {
                    return;
                }
            } catch (RuntimeException notYet) {
                last = notYet;
            }
            sleep(Duration.ofSeconds(1));
        }
        throw new SeedException("the API did not become healthy within 3 minutes", last);
    }

    JsonNode get(String path, String authorization) {
        HttpRequest.Builder request = request(path, authorization);
        return send(request.GET().build(), "GET " + path);
    }

    JsonNode post(String path, Object body, String authorization, String idempotencyKey) {
        HttpRequest.Builder request = request(path, authorization);
        request.header("Idempotency-Key", idempotencyKey);
        return send(request.POST(jsonBody(body)).build(), "POST " + path);
    }

    JsonNode postWithoutIdempotency(String path, Object body, String authorization) {
        HttpRequest.Builder request = request(path, authorization);
        return send(request.POST(jsonBody(body)).build(), "POST " + path);
    }

    JsonNode put(String path, Object body, String authorization, String idempotencyKey) {
        HttpRequest.Builder request = request(path, authorization);
        request.header("Idempotency-Key", idempotencyKey);
        return send(request.PUT(jsonBody(body)).build(), "PUT " + path);
    }

    /** Signs the demo merchant in and keeps the session cookie plus the CSRF token. */
    Session login(String email, String password) {
        HttpResponse<byte[]> response = sendRaw(request("/auth/login", null)
                .POST(jsonBody(Map.of("email", email, "password", password))).build(),
                "POST /auth/login");
        Map<String, String> cookies = cookies(response);
        JsonNode body = parse(response.body(), "POST /auth/login");
        String csrf = body.path("csrf_token").asString();
        if (csrf == null || csrf.isBlank()) {
            throw new SeedException("POST /auth/login returned no csrf_token");
        }
        return new Session(cookies, csrf);
    }

    /** A dashboard session: the cookies it must replay and the CSRF token mutating calls need. */
    record Session(Map<String, String> cookies, String csrfToken) {

        String cookieHeader() {
            StringBuilder header = new StringBuilder();
            cookies.forEach((name, value) -> {
                if (!header.isEmpty()) {
                    header.append("; ");
                }
                header.append(name).append('=').append(value);
            });
            return header.toString();
        }
    }

    /** A mutating call with the demo session and its CSRF token, against {@code /sim-control}. */
    JsonNode postSession(String path, Object body, Session session) {
        return session("POST", path, body, session);
    }

    /** A session-authenticated PUT, used by {@code PUT /sim-control/faults}. */
    JsonNode putSession(String path, Object body, Session session) {
        return session("PUT", path, body, session);
    }

    private JsonNode session(String method, String path, Object body, Session session) {
        HttpRequest.Builder request = request(path, null)
                .header("Cookie", session.cookieHeader())
                .header("X-CSRF-Token", session.csrfToken());
        return send(request.method(method, jsonBody(body)).build(), method + " " + path);
    }

    private HttpRequest.Builder request(String path, String authorization) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(READ_TIMEOUT)
                .header("Accept", "application/json, application/problem+json")
                .header("Content-Type", "application/json");
        if (authorization != null && !authorization.isBlank()) {
            request.header("Authorization", authorization);
        }
        return request;
    }

    private HttpRequest.BodyPublisher jsonBody(Object body) {
        try {
            return HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body),
                    StandardCharsets.UTF_8);
        } catch (RuntimeException malformed) {
            throw new SeedException("cannot serialise the request body", malformed);
        }
    }

    JsonNode getAbsolute(String url) {
        return send(HttpRequest.newBuilder(URI.create(url)).timeout(READ_TIMEOUT)
                .header("Accept", "application/json")
                .GET().build(), "GET " + url);
    }

    JsonNode putAbsolute(String url, Object body) {
        return send(HttpRequest.newBuilder(URI.create(url)).timeout(READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .PUT(jsonBody(body)).build(), "PUT " + url);
    }

    private JsonNode send(HttpRequest request, String what) {
        HttpResponse<byte[]> response = sendRaw(request, what);
        return parse(response.body(), what);
    }

    private HttpResponse<byte[]> sendRaw(HttpRequest request, String what) {
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw failure(response.statusCode(), response.body(), what);
            }
            return response;
        } catch (HttpTimeoutException timeout) {
            throw new SeedException("the API did not answer " + what + " within " + READ_TIMEOUT, timeout);
        } catch (ConnectException unreachable) {
            throw new SeedException("cannot reach the API for " + what, unreachable);
        } catch (IOException failure) {
            throw new SeedException("the call " + what + " failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SeedException("the call " + what + " was interrupted", interrupted);
        }
    }

    private JsonNode parse(byte[] body, String what) {
        if (body == null || body.length == 0) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(body);
        } catch (RuntimeException malformed) {
            throw new SeedException(what + " returned a body the seed cannot parse", malformed);
        }
    }

    private SeedException failure(int status, byte[] body, String what) {
        JsonNode problem = body == null || body.length == 0 ? null : parse(body, what);
        String code = problem == null ? null : problem.path("code").asString();
        String detail = problem == null ? null : problem.path("detail").asString();
        return new SeedException(status, what + " answered " + status
                + (code == null ? "" : " " + code)
                + (detail == null ? "" : ": " + detail));
    }

    private static Map<String, String> cookies(HttpResponse<byte[]> response) {
        Map<String, String> cookies = new LinkedHashMap<>();
        List<String> headers = response.headers().allValues("set-cookie");
        for (String header : headers) {
            int end = header.indexOf(';');
            String pair = end < 0 ? header : header.substring(0, end);
            int equals = pair.indexOf('=');
            if (equals > 0) {
                cookies.put(pair.substring(0, equals).trim(), pair.substring(equals + 1).trim());
            }
        }
        return cookies;
    }

    /** Sleeps without swallowing an interrupt; the seed is one-shot and has nothing to cancel. */
    static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SeedException("the seed was interrupted", interrupted);
        }
    }

    /** Polls until {@code condition} is true or the timeout expires. */
    static void await(String what, Duration timeout, Supplier<Boolean> condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(condition.get())) {
                return;
            }
            sleep(Duration.ofMillis(250));
        }
        throw new SeedException("timed out after " + timeout.toSeconds() + "s waiting for " + what);
    }
}
