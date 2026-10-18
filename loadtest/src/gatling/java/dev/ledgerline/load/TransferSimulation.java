package dev.ledgerline.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.util.UUID;

/**
 * The FR-1.28 load scenario: a 30-second warm-up ramp to 64 concurrent users, then 120 seconds of
 * closed workload at 64 users posting transfers among 1,000 seeded accounts, every request with a
 * fresh {@code Idempotency-Key} and the bearer key from {@code LEDGERLINE_LOAD_API_KEY}. The
 * pass/fail floors are Gatling assertions: error rate below 0.5 %, p99 below 250 ms and throughput
 * at least 300 transfers/s. The summary writer records the measured numbers.
 *
 * <p>Not run this wave (it needs the Wave 3 API); the skeletons and floors are ready for Wave 3.
 */
public class TransferSimulation extends Simulation {

    private static final String BASE_URL = System.getenv().getOrDefault("LEDGERLINE_LOAD_BASE_URL",
            "http://localhost:8080");
    private static final String API_KEY = System.getenv("LEDGERLINE_LOAD_API_KEY");
    private static final long SEED = Long.parseLong(System.getenv().getOrDefault("LEDGERLINE_LOAD_SEED", "42"));

    private final HttpProtocolBuilder protocol = http
            .baseUrl(BASE_URL)
            .acceptHeader("application/json, application/problem+json")
            .contentTypeHeader("application/json");

    private final ScenarioBuilder transfer = scenario("transfer")
            .feed(LoadAccounts.transfers(SEED))
            .exec(http("transfer")
                    .post("/v1/ledger/transfers")
                    .header("Authorization", "Bearer " + requireApiKey())
                    .header("Idempotency-Key", session -> UUID.randomUUID().toString())
                    .body(StringBody(session -> """
                            {"from_account":"%s","to_account":"%s","amount_minor":%s,"currency":"CAD"}"""
                            .formatted(session.getString("from_account"), session.getString("to_account"),
                                    session.get("amount_minor"))))
                    .check(status().saveAs("transfer_status")))
            .exec(session -> {
                LoadCounters.record(session.getString("transfer_status"));
                return session;
            });

    {
        setUp(transfer.injectClosed(
                rampConcurrentUsers(0).to(64).during(30),
                constantConcurrentUsers(64).during(120)))
                .protocols(protocol)
                .assertions(
                        global().failedRequests().percent().lt(0.5),
                        global().responseTime().percentile(99.0).lt(250),
                        global().requestsPerSec().gte(300.0));
    }

    @Override
    public void after() {
        LoadCounters.writeAndReport();
    }

    private static String requireApiKey() {
        if (API_KEY == null || API_KEY.isBlank()) {
            throw new IllegalStateException("LEDGERLINE_LOAD_API_KEY must hold the bearer key of a "
                    + "seeded merchant before TransferSimulation can run");
        }
        return API_KEY;
    }
}
