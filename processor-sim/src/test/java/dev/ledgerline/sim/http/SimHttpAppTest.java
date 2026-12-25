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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * FR-1.13: every endpoint of the simulator's HTTP app, exercised over a random port with a real
 * client. The timeout case uses a client timeout shorter than the configured hold: the caller sees
 * a timeout, the charge is recorded, and lookup resolves it (FR-1.14).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // another program can take the same port on 127.0.0.1 from a server on every address
        "server.address=127.0.0.1",
        "processor-sim.seed=20261017",
        "processor-sim.injection.latency-p50-ms=0",
        "processor-sim.injection.latency-p99-ms=0",
        // long enough that only advancing the simulated clock opens a dispute, however slow the machine is
        "processor-sim.delays.dispute-open-ms=60000",
        "processor-sim.delays.dispute-resolve-ms=60000",
        "processor-sim.delays.payout-ms=50",
        "processor-sim.delays.timeout-hold-ms=400",
})
class SimHttpAppTest {

    private static final String CLEAN_FAULTS = """
            {"decline_rate": 0, "timeout_rate": 0, "error_rate": 0, "latency_p50_ms": 0, "latency_p99_ms": 0,
             "settlement_drop_rate": 0, "settlement_duplicate_rate": 0, "settlement_amount_skew_minor": 0,
             "payout_failure_rate": 0, "seed": 20261017}
            """;

    /** Only there to end a hung call; the first request after start-up can take seconds on a busy machine. */
    private static final Duration PATIENCE = Duration.ofSeconds(30);

    private static final AtomicLong KEYS = new AtomicLong();

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(PATIENCE).build();
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void restoreCleanFaults() throws Exception {
        call("PUT", "/sim/v1/faults", null, CLEAN_FAULTS, PATIENCE);
    }

    @Test
    void aChargeIsApprovedAndReadableByReferenceAndByKey() throws Exception {
        String key = key();
        String body = """
                {"amount_minor": 10000, "currency": "CAD", "payment_method": "pm_test_visa",
                 "object_id": "pi_1", "merchant_ref": "mch_1"}
                """;

        JsonNode result = json(post("/sim/v1/charges", key, body));

        assertThat(result.get("outcome").asString()).isEqualTo("approved");
        assertThat(result.get("delivery").asString()).isEqualTo("delivered");
        assertThat(result.get("processor_ref").asString()).startsWith("ch_");
        assertThat(result.get("processor_fee_minor").asLong()).isEqualTo(30);

        JsonNode byRef = json(get("/sim/v1/charges/" + result.get("processor_ref").asString()));
        assertThat(byRef.get("idempotency_key").asString()).isEqualTo(key);
        assertThat(byRef.get("object_id").asString()).isEqualTo("pi_1");
        assertThat(byRef.get("merchant_ref").asString()).isEqualTo("mch_1");
        assertThat(byRef.get("card").get("brand").asString()).isEqualTo("visa");
        assertThat(byRef.get("card").get("last4").asString()).isEqualTo("4242");
        assertThat(byRef.get("occurred_at").asString()).endsWith("Z");

        JsonNode byKey = json(get("/sim/v1/charges?idempotency_key=" + key));
        assertThat(byKey.get("processor_ref").asString()).isEqualTo(result.get("processor_ref").asString());
    }

    @Test
    void aReplayReturnsTheRecordedCharge() throws Exception {
        String key = key();
        String body = """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "pm_test_visa"}
                """;

        JsonNode first = json(post("/sim/v1/charges", key, body));
        JsonNode replay = json(post("/sim/v1/charges", key, body));

        assertThat(replay.get("processor_ref").asString()).isEqualTo(first.get("processor_ref").asString());
    }

    @Test
    void aPostWithoutAnIdempotencyKeyIsRejected() throws Exception {
        Response response = post("/sim/v1/charges", null, """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "pm_test_visa"}
                """);

        assertThat(response.status()).isEqualTo(400);
        assertThat(json(response).get("code").asString()).isEqualTo("missing_idempotency_key");
    }

    @Test
    void anUnknownCardIsDeclinedWithTestModeOnly() throws Exception {
        JsonNode result = json(post("/sim/v1/charges", key(), """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "5555555555554444"}
                """));

        assertThat(result.get("outcome").asString()).isEqualTo("declined");
        assertThat(result.get("decline_code").asString()).isEqualTo("test_mode_only");
        assertThat(result.get("processor_ref").isNull()).isTrue();
    }

    @Test
    void aDeclineCardDeclinesWithItsDocumentedCode() throws Exception {
        JsonNode result = json(post("/sim/v1/charges", key(), """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "pm_test_decline_insufficient_funds"}
                """));

        assertThat(result.get("outcome").asString()).isEqualTo("declined");
        assertThat(result.get("decline_code").asString()).isEqualTo("insufficient_funds");
    }

    @Test
    void refundsWorkAndReplay() throws Exception {
        JsonNode charge = json(post("/sim/v1/charges", key(), """
                {"amount_minor": 5000, "currency": "CAD", "payment_method": "pm_test_visa"}
                """));
        String chargeRef = charge.get("processor_ref").asString();
        String refundBody = """
                {"amount_minor": 2500, "currency": "CAD", "charge_ref": "%s", "object_id": "re_1"}
                """.formatted(chargeRef);
        String refundKey = key();

        JsonNode refund = json(post("/sim/v1/refunds", refundKey, refundBody));
        JsonNode replay = json(post("/sim/v1/refunds", refundKey, refundBody));
        JsonNode unknown = json(post("/sim/v1/refunds", key(), """
                {"amount_minor": 100, "currency": "CAD", "charge_ref": "ch_missing"}
                """));

        assertThat(refund.get("outcome").asString()).isEqualTo("approved");
        assertThat(refund.get("processor_ref").asString()).startsWith("rf_");
        assertThat(replay.get("processor_ref").asString()).isEqualTo(refund.get("processor_ref").asString());
        assertThat(unknown.get("decline_code").asString()).isEqualTo("charge_not_found");
    }

    @Test
    void aPayoutIsPendingUntilTheClockAdvances() throws Exception {
        String key = key();
        String body = """
                {"amount_minor": 3000, "currency": "CAD", "destination_ref": "bank_acct_1"}
                """;

        JsonNode submitted = json(post("/sim/v1/payouts", key, body));
        assertThat(submitted.get("outcome").asString()).isEqualTo("pending");

        JsonNode clock = json(post("/sim/v1/clock/advance", null, """
                {"duration_seconds": 1}
                """));
        assertThat(clock.get("advanced_seconds").asLong()).isEqualTo(1);
        assertThat(clock.get("now").asString()).endsWith("Z");

        JsonNode resolved = json(post("/sim/v1/payouts", key, body));
        assertThat(resolved.get("outcome").asString()).isEqualTo("approved");

        JsonNode events = json(get("/sim/v1/events"));
        assertThat(events.get("events")).anySatisfy(event ->
                assertThat(event.get("type").asString()).isEqualTo("payout.paid"));
    }

    @Test
    void theEventFeedExposesDisputesAndPaginates() throws Exception {
        json(post("/sim/v1/charges", key(), """
                {"amount_minor": 1000, "currency": "CAD", "payment_method": "pm_test_dispute"}
                """));
        json(post("/sim/v1/charges", key(), """
                {"amount_minor": 2000, "currency": "CAD", "payment_method": "pm_test_dispute"}
                """));

        assertThat(disputeEvents(allEvents())).isEmpty();

        json(post("/sim/v1/clock/advance", null, "{\"duration_seconds\": 121}"));

        List<JsonNode> disputes = disputeEvents(allEvents());
        assertThat(disputes).hasSize(4);
        assertThat(disputes).filteredOn(event -> event.get("type").asString().equals("dispute.opened"))
                .hasSize(2);
        assertThat(disputes).extracting(event -> event.get("data").get("amount_minor").asLong())
                .contains(1000L, 2000L);
        assertThat(disputes).allSatisfy(event -> {
            assertThat(event.get("id").asString()).startsWith("evt_");
            assertThat(event.get("occurred_at").asString()).endsWith("Z");
        });

        JsonNode firstPage = json(get("/sim/v1/events?limit=1"));
        assertThat(firstPage.get("events").size()).isEqualTo(1);
        assertThat(firstPage.get("next_cursor").asString()).startsWith("evt_");

        Response badCursor = get("/sim/v1/events?after=evt_does_not_exist");
        assertThat(badCursor.status()).isEqualTo(400);
        assertThat(json(badCursor).get("code").asString()).isEqualTo("invalid_request");
    }

    @Test
    void theSettlementFileHasTheCsvContentTypeAndTheExactHeader() throws Exception {
        JsonNode charge = json(post("/sim/v1/charges", key(), """
                {"amount_minor": 10000, "currency": "CAD", "payment_method": "pm_test_visa",
                 "object_id": "pi_csv", "merchant_ref": "mch_1"}
                """));
        String ref = charge.get("processor_ref").asString();
        String date = json(get("/sim/v1/charges/" + ref)).get("occurred_at").asString().substring(0, 10);

        Response response = get("/sim/v1/settlements/" + date + ".csv");

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.contentType()).startsWith("text/csv");
        assertThat(response.body()).startsWith("settlement_date,record_type,processor_ref,idempotency_key,"
                + "ledgerline_object_id,merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at\r\n");
        assertThat(response.body()).contains("," + ref + ",");
        assertThat(response.body()).contains(",10000,30,9970,");
    }

    @Test
    void phantomCountRoundTripsAndAppearsInTheSettlementFile() throws Exception {
        String key = key();
        JsonNode charge = json(post("/sim/v1/charges", key, """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "pm_test_visa"}
                """));
        JsonNode updated = json(call("PUT", "/sim/v1/faults", null, """
                {"decline_rate": 0, "timeout_rate": 0, "error_rate": 0, "latency_p50_ms": 0, "latency_p99_ms": 0,
                 "settlement_drop_rate": 0, "settlement_duplicate_rate": 0, "settlement_amount_skew_minor": 0,
                 "settlement_phantom_count": 1, "payout_failure_rate": 0, "seed": 20261017}
                """, PATIENCE));
        assertThat(updated.get("settlement_phantom_count").asInt()).isEqualTo(1);
        assertThat(json(get("/sim/v1/faults")).get("settlement_phantom_count").asInt()).isEqualTo(1);

        java.time.LocalDate businessDate = java.time.LocalDate.ofInstant(
                java.time.Instant.parse(json(get("/sim/v1/charges/"
                        + charge.get("processor_ref").asString())).get("occurred_at").asString()),
                java.time.ZoneOffset.UTC);
        Response settlement = call("GET", "/sim/v1/settlements/" + businessDate + ".csv", null, null,
                PATIENCE);
        assertThat(settlement.status()).isEqualTo(200);
        long rows = settlement.body().lines().filter(line -> line.contains(",mch_phantom,")).count();
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void faultsRoundTripAndAffectNewCharges() throws Exception {
        JsonNode current = json(get("/sim/v1/faults"));
        assertThat(current.get("seed").asLong()).isEqualTo(20261017);
        assertThat(current.get("decline_rate").asDouble()).isZero();

        JsonNode updated = json(call("PUT", "/sim/v1/faults", null, """
                {"decline_rate": 1.0, "timeout_rate": 0, "error_rate": 0, "latency_p50_ms": 0, "latency_p99_ms": 0,
                 "settlement_drop_rate": 0, "settlement_duplicate_rate": 0, "settlement_amount_skew_minor": 0,
                 "payout_failure_rate": 0, "seed": 20261017}
                """, PATIENCE));

        assertThat(updated.get("decline_rate").asDouble()).isEqualTo(1.0);
        JsonNode declined = json(post("/sim/v1/charges", key(), """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "pm_test_visa"}
                """));
        assertThat(declined.get("outcome").asString()).isEqualTo("declined");
        assertThat(declined.get("decline_code").asString()).isEqualTo("do_not_honor");
    }

    @Test
    void anInjectedServerErrorReturns500AndTheChargeStaysResolvable() throws Exception {
        String key = key();
        call("PUT", "/sim/v1/faults", null, """
                {"decline_rate": 0, "timeout_rate": 0, "error_rate": 1.0, "latency_p50_ms": 0, "latency_p99_ms": 0,
                 "settlement_drop_rate": 0, "settlement_duplicate_rate": 0, "settlement_amount_skew_minor": 0,
                 "payout_failure_rate": 0, "seed": 20261017}
                """, PATIENCE);

        Response failed = post("/sim/v1/charges", key, """
                {"amount_minor": 500, "currency": "CAD", "payment_method": "pm_test_visa"}
                """);
        assertThat(failed.status()).isEqualTo(500);
        assertThat(json(failed).get("code").asString()).isEqualTo("processor_error");

        JsonNode resolved = json(get("/sim/v1/charges?idempotency_key=" + key));
        assertThat(resolved.get("outcome").asString()).isEqualTo("approved");
    }

    @Test
    void aTimeoutChargeHoldsPastTheClientTimeoutButIsRecordedAndResolvable() throws Exception {
        String key = key();
        HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/sim/v1/charges"))
                .timeout(Duration.ofMillis(150))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"amount_minor": 900, "currency": "CAD", "payment_method": "pm_test_timeout"}
                        """))
                .build();

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> http.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(HttpTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isGreaterThanOrEqualTo(Duration.ofMillis(100));

        JsonNode resolved = json(get("/sim/v1/charges?idempotency_key=" + key));
        assertThat(resolved.get("outcome").asString()).isEqualTo("approved");
        assertThat(resolved.get("card").get("last4").asString()).isEqualTo("0119");
    }

    @Test
    void theClockIsReadableWithoutMovingIt() throws Exception {
        JsonNode before = json(get("/sim/v1/clock"));
        assertThat(before.get("now").asString()).endsWith("Z");

        JsonNode advanced = json(post("/sim/v1/clock/advance", null, "{\"duration_seconds\": 60}"));
        JsonNode after = json(get("/sim/v1/clock"));

        assertThat(after.get("now").asString()).endsWith("Z");
        assertThat(java.time.Instant.parse(after.get("now").asString()))
                .isAfterOrEqualTo(java.time.Instant.parse(advanced.get("now").asString()));
        assertThat(java.time.Instant.parse(before.get("now").asString()))
                .isBefore(java.time.Instant.parse(advanced.get("now").asString()));
    }

    @Test
    void clockAdvancesAreValidated() throws Exception {
        assertThat(post("/sim/v1/clock/advance", null, "{\"duration_seconds\": 0}").status()).isEqualTo(400);
        assertThat(post("/sim/v1/clock/advance", null, "{\"duration_seconds\": 40000000}").status()).isEqualTo(400);
        assertThat(post("/sim/v1/clock/advance", null, "{}").status()).isEqualTo(400);
    }

    @Test
    void unknownReferencesAndBadDatesAreRejected() throws Exception {
        assertThat(get("/sim/v1/charges/ch_missing").status()).isEqualTo(404);
        assertThat(get("/sim/v1/charges?idempotency_key=missing").status()).isEqualTo(404);
        assertThat(get("/sim/v1/settlements/not-a-date.csv").status()).isEqualTo(400);
        assertThat(get("/sim/v1/charges").status()).isEqualTo(400);
        assertThat(post("/sim/v1/charges", key(), "{not json").status()).isEqualTo(400);
    }

    private List<JsonNode> allEvents() throws IOException, InterruptedException {
        List<JsonNode> all = new ArrayList<>();
        String cursor = null;
        while (true) {
            String path = "/sim/v1/events?limit=100" + (cursor == null ? "" : "&after=" + cursor);
            JsonNode page = json(get(path));
            for (JsonNode event : page.get("events")) {
                all.add(event);
            }
            if (page.get("next_cursor").isNull()) {
                return all;
            }
            cursor = page.get("next_cursor").asString();
        }
    }

    private static List<JsonNode> disputeEvents(List<JsonNode> events) {
        return events.stream()
                .filter(event -> event.get("type").asString().startsWith("dispute."))
                .toList();
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private static String key() {
        return "it-" + KEYS.incrementAndGet();
    }

    private Response get(String path) throws IOException, InterruptedException {
        return call("GET", path, null, null, PATIENCE);
    }

    private Response post(String path, String idempotencyKey, String body) throws IOException, InterruptedException {
        return call("POST", path, idempotencyKey, body, PATIENCE);
    }

    private Response call(String method, String path, String idempotencyKey, String body, Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base() + path)).timeout(timeout);
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(), response.headers().firstValue("Content-Type").orElse(""));
    }

    private JsonNode json(Response response) {
        return mapper.readTree(response.body());
    }

    record Response(int status, String body, String contentType) {
    }
}
