package dev.ledgerline.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.util.UUID;

/**
 * The hot-account scenario (FR-1.28): every transfer moves between the same two accounts at 16
 * concurrent users for a minute. It exists to measure optimistic-concurrency retry pressure, so it
 * has no throughput floor and no assertions; {@code after()} prints the observed conflict rate as
 * {@code RETRY RATE: conflicts=… retry_rate=…%}.
 */
public class HotAccountSimulation extends Simulation {

    private static final String BASE_URL = System.getenv().getOrDefault("LEDGERLINE_LOAD_BASE_URL",
            "http://localhost:8080");
    private static final String API_KEY = System.getenv("LEDGERLINE_LOAD_API_KEY");
    private static final long SEED = Long.parseLong(System.getenv().getOrDefault("LEDGERLINE_LOAD_SEED", "42"));

    private final HttpProtocolBuilder protocol = http
            .baseUrl(BASE_URL)
            .acceptHeader("application/json, application/problem+json")
            .contentTypeHeader("application/json");

    private final ScenarioBuilder hotAccount = scenario("hot-account")
            .feed(LoadAccounts.hotAccounts(SEED))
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
        setUp(hotAccount.injectClosed(constantConcurrentUsers(16).during(60)))
                .protocols(protocol);
    }

    @Override
    public void after() {
        LoadCounters.writeAndReport();
    }

    private static String requireApiKey() {
        if (API_KEY == null || API_KEY.isBlank()) {
            throw new IllegalStateException("LEDGERLINE_LOAD_API_KEY must hold the bearer key of a "
                    + "seeded merchant before HotAccountSimulation can run");
        }
        return API_KEY;
    }
}
