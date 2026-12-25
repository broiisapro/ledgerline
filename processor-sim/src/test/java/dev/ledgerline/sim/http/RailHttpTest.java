package dev.ledgerline.sim.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Every endpoint of the simulated bank rail, over a random port with a real client. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // another program can take the same port on 127.0.0.1 from a server on every address
        "server.address=127.0.0.1",
        "processor-sim.seed=20261017",
        "processor-sim.delays.timeout-hold-ms=400",
})
class RailHttpTest {

    private static final AtomicLong KEYS = new AtomicLong();

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    @AfterEach
    void clearFaults() throws Exception {
        faults(0, 0, 0);
    }

    @Test
    void aRequestIsCreatedOnceAndReadBackByReferenceAndKey() throws Exception {
        String key = key();
        Instant expiresAt = now().plusSeconds(3_600);
        String body = """
                {"payer_handle": "payer@example.test", "amount_minor": 2500, "currency": "CAD",
                 "memo": "Invoice 7", "expires_at": "%s", "object_id": "mr_1", "merchant_ref": "mch_1"}
                """.formatted(expiresAt);

        JsonNode created = ok(post("/requests", key, body));
        assertThat(created.get("status").asString()).isEqualTo("requested");
        assertThat(created.get("delivery").asString()).isEqualTo("delivered");
        assertThat(created.get("rail_ref").asString()).startsWith("rail_");
        assertThat(created.get("resolved_at").isNull()).isTrue();

        JsonNode replay = ok(post("/requests", key, body));
        assertThat(replay.get("rail_ref")).isEqualTo(created.get("rail_ref"));

        JsonNode byRef = ok(get("/requests/" + created.get("rail_ref").asString()));
        assertThat(byRef).isEqualTo(ok(get("/requests?idempotency_key=" + key)));
        assertThat(byRef.has("delivery")).isFalse();
        assertThat(byRef.get("payer_handle").asString()).isEqualTo("payer@example.test");
        assertThat(byRef.get("amount_minor").asLong()).isEqualTo(2_500);
        assertThat(byRef.get("memo").asString()).isEqualTo("Invoice 7");
        assertThat(byRef.get("object_id").asString()).isEqualTo("mr_1");
        assertThat(Instant.parse(byRef.get("expires_at").asString())).isEqualTo(expiresAt);
    }

    @Test
    void acceptDeclineAndCancelCloseARequestOnce() throws Exception {
        String accepted = create();
        assertThat(ok(act(accepted, "accept")).get("status").asString()).isEqualTo("accepted");
        assertThat(act(accepted, "accept").status()).isEqualTo(200);
        assertConflict(act(accepted, "cancel"), "accepted");

        String declined = create();
        assertThat(ok(act(declined, "decline")).get("decline_code").asString()).isEqualTo("payer_declined");
        assertConflict(act(declined, "accept"), "declined");

        String cancelled = create();
        assertThat(ok(act(cancelled, "cancel")).get("status").asString()).isEqualTo("cancelled");
        assertConflict(act(cancelled, "accept"), "cancelled");
    }

    @Test
    void aRequestExpiresOnTheSimulatorsClock() throws Exception {
        String ref = create();

        call("POST", "/sim/v1/clock/advance", null, "{\"duration_seconds\": 3601}", Duration.ofSeconds(5));

        assertThat(ok(get("/requests/" + ref)).get("status").asString()).isEqualTo("expired");
        assertConflict(act(ref, "accept"), "expired");
    }

    @Test
    void theSettlementFileListsAcceptedRequests() throws Exception {
        String ref = create();
        String acceptedAt = ok(act(ref, "accept")).get("resolved_at").asString();

        Response file = get("/settlements/" + acceptedAt.substring(0, 10) + ".csv");

        assertThat(file.status()).isEqualTo(200);
        assertThat(file.contentType()).startsWith("text/csv");
        assertThat(file.body()).startsWith("settlement_date,record_type,processor_ref,")
                .contains(",MONEY_REQUEST," + ref + ",").contains(",CAD,2500,0,2500," + acceptedAt + "\r\n");
    }

    @Test
    void theProcessorsFaultControlsReachTheRail() throws Exception {
        faults(0, 0, 1);
        String key = key();
        Response failed = post("/requests", key, body(now().plusSeconds(60)));
        assertThat(failed.status()).isEqualTo(500);
        assertThat(json(failed).get("code").asString()).isEqualTo("rail_error");
        String ref = ok(get("/requests?idempotency_key=" + key)).get("rail_ref").asString();

        faults(1, 0, 0);
        JsonNode refused = ok(act(ref, "accept"));
        assertThat(refused.get("status").asString()).isEqualTo("declined");
        assertThat(refused.get("decline_code").asString()).isIn("insufficient_funds", "payer_bank_rejected");
    }

    @Test
    void aTimedOutRequestIsRecordedAndFoundByKey() throws Exception {
        faults(0, 1, 0);
        String key = key();
        String body = body(now().plusSeconds(60));

        assertThatThrownBy(() -> call("POST", "/sim/v1/rail/requests", key, body, Duration.ofMillis(150)))
                .isInstanceOf(HttpTimeoutException.class);

        assertThat(ok(get("/requests?idempotency_key=" + key)).get("status").asString()).isEqualTo("requested");
    }

    @Test
    void badInputAndUnknownRequestsAreRejected() throws Exception {
        String valid = body(now().plusSeconds(60));
        assertInvalid(post("/requests", null, valid), "missing_idempotency_key");
        assertInvalid(post("/requests", key(), valid.replace("\"CAD\"", "\"USD\"")), "invalid_request");
        assertInvalid(post("/requests", key(), valid.replace("2500", "0")), "invalid_request");
        assertInvalid(post("/requests", key(), valid.replace("payer@example.test", " ")), "invalid_request");
        assertInvalid(post("/requests", key(), valid.replaceAll("\"expires_at\": \"[^\"]*\"",
                "\"expires_at\": \"tomorrow\"")), "invalid_request");
        assertInvalid(get("/requests"), "invalid_request");
        assertInvalid(get("/settlements/not-a-date.csv"), "invalid_request");
        assertThat(get("/requests/rail_missing").status()).isEqualTo(404);
        assertThat(get("/requests?idempotency_key=missing").status()).isEqualTo(404);
        assertThat(act("rail_missing", "accept").status()).isEqualTo(404);
    }

    private String create() throws Exception {
        return ok(post("/requests", key(), body(now().plusSeconds(3_600)))).get("rail_ref").asString();
    }

    private static String body(Instant expiresAt) {
        return """
                {"payer_handle": "payer@example.test", "amount_minor": 2500, "currency": "CAD",
                 "expires_at": "%s"}
                """.formatted(expiresAt);
    }

    private Instant now() throws Exception {
        return Instant.parse(json(call("GET", "/sim/v1/clock", null, null, Duration.ofSeconds(5)))
                .get("now").asString());
    }

    private void faults(int decline, int timeout, int error) throws Exception {
        Response updated = call("PUT", "/sim/v1/faults", null, """
                {"decline_rate": %d, "timeout_rate": %d, "error_rate": %d, "latency_p50_ms": 0,
                 "latency_p99_ms": 0, "seed": 20261017}
                """.formatted(decline, timeout, error), Duration.ofSeconds(5));
        assertThat(updated.status()).isEqualTo(200);
    }

    private void assertConflict(Response response, String status) {
        assertThat(response.status()).isEqualTo(409);
        assertThat(json(response).get("code").asString()).isEqualTo("request_closed");
        assertThat(json(response).get("detail").asString()).endsWith(status);
    }

    private void assertInvalid(Response response, String code) {
        assertThat(response.status()).isEqualTo(400);
        assertThat(json(response).get("code").asString()).isEqualTo(code);
    }

    private Response act(String ref, String action) throws Exception {
        return post("/requests/" + ref + "/" + action, null, null);
    }

    private Response get(String path) throws Exception {
        return call("GET", "/sim/v1/rail" + path, null, null, Duration.ofSeconds(5));
    }

    private Response post(String path, String idempotencyKey, String body) throws Exception {
        return call("POST", "/sim/v1/rail" + path, idempotencyKey, body, Duration.ofSeconds(5));
    }

    private Response call(String method, String path, String idempotencyKey, String body, Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(timeout);
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        HttpResponse<String> response = http.send(builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(),
                response.headers().firstValue("Content-Type").orElse(""));
    }

    private JsonNode ok(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private JsonNode json(Response response) {
        return mapper.readTree(response.body());
    }

    private static String key() {
        return "rail-" + KEYS.incrementAndGet();
    }

    private record Response(int status, String body, String contentType) {
    }
}
