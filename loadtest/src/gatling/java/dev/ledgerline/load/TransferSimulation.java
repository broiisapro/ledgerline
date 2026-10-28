package dev.ledgerline.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.bodyString;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.util.Locale;

/**
 * The FR-1.28 load scenario: a 30-second warm-up ramp to 64 concurrent users, then 120 seconds of
 * closed workload at 64 users posting transfers among the seed's 1,000 accounts, every request with
 * a fresh {@code Idempotency-Key} (K32) and the bearer key from the Wave 3 seed. The pass/fail
 * floors are Gatling assertions: error rate below 0.5 %, p99 below 250 ms and throughput at least
 * 300 transfers/s. The summary writer records the measured numbers in
 * {@code loadtest/build/reports/summary.json}.
 *
 * <p>Before the injection, {@link LoadFunding} tops up every seeded account through balanced
 * opening entries, so an earlier run that drove the accounts to their overdraft limit cannot turn
 * the measured profile into a run of {@code 422 insufficient_funds} answers.
 *
 * <p>{@code -Dledgerline.load.duration=short} (or {@code LEDGERLINE_LOAD_DURATION=short}) runs a
 * 20-second development smoke without the throughput floors, so the pipeline can be exercised
 * while other work is running. The full run is what the README's numbers come from.
 * {@code LEDGERLINE_LOAD_FUNDING=off} skips the top-up for a deliberate error-path test.
 *
 * <pre>
 *   docker compose -p ll-agent-f up -d --build --wait
 *   LEDGERLINE_LOAD_API_KEY=sk_test_… ./gradlew :loadtest:gatlingRun \
 *       --simulation=dev.ledgerline.load.TransferSimulation
 * </pre>
 */
public class TransferSimulation extends Simulation {

    private static final String BASE_URL = System.getenv().getOrDefault("LEDGERLINE_LOAD_BASE_URL",
            "http://localhost:8080");
    private static final long SEED = Long.parseLong(System.getenv().getOrDefault("LEDGERLINE_LOAD_SEED", "42"));
    private static final boolean SHORT = LoadProfile.shortRun();
    private static final int USERS = SHORT ? 8 : 64;

    private final HttpProtocolBuilder protocol = http
            .baseUrl(BASE_URL)
            // A closed workload keeps 64 users in flight for the whole window. Every user runs one
            // request, so without a shared pool each request would open its own TCP connection;
            // at FR-1.28 rates that exhausts the host's ephemeral ports and the resulting
            // `Can't assign requested address` failures have nothing to do with the API. Sharing
            // the pool keeps the network cost out of the measurement while the scenario and the
            // assertions stay exactly the same.
            .shareConnections()
            .acceptHeader("application/json, application/problem+json")
            .contentTypeHeader("application/json");

    private final ScenarioBuilder transfer = scenario("transfer")
            .feed(LoadAccounts.transfers(SEED))
            .exec(http("transfer")
                    .post("/v1/ledger/transfers")
                    .header("Authorization", "Bearer " + LoadAccounts.requireApiKey())
                    .header("Idempotency-Key", session -> LoadProfile.idempotencyKey())
                    .body(StringBody(session -> """
                            {"from_account":"%s","to_account":"%s","amount_minor":%s,"currency":"CAD"}"""
                            .formatted(session.getString("from_account"), session.getString("to_account"),
                                    session.get("amount_minor"))))
                    // Capture before the status check so a failed request still carries its status
                    // and problem body into the classifier.
                    .check(status().saveAs("transfer_status"))
                    .check(bodyString().optional().saveAs("transfer_body"))
                    .check(status().is(201)))
            .exec(session -> {
                LoadCounters.record(
                        session.contains("transfer_status") ? session.getString("transfer_status") : null,
                        session.contains("transfer_body") ? session.getString("transfer_body") : null);
                return session;
            });

    {
        System.out.printf(Locale.ROOT, "LOAD ACCOUNTS: %s%n", LoadAccounts.describeAccountsSource(SEED));
        var configuration = setUp(transfer.injectClosed(
                        rampConcurrentUsers(0).to(USERS).during(SHORT ? 4 : 30),
                        constantConcurrentUsers(USERS).during(SHORT ? 16 : 120)))
                .protocols(protocol);
        if (!SHORT) {
            configuration.assertions(
                    global().failedRequests().percent().lt(0.5),
                    global().responseTime().percentile(99.0).lt(250),
                    global().requestsPerSec().gte(300.0));
        }
    }

    @Override
    public void before() {
        if (LoadProfile.fundingEnabled() && LoadAccounts.usesSeededAccounts()) {
            LoadFunding.topUp(BASE_URL, LoadAccounts.requireApiKey(), LoadAccounts.accountIds(SEED),
                    LoadFunding.DEFAULT_TOP_UP_MINOR);
        }
        LoadCounters.startRun(BASE_URL);
    }

    @Override
    public void after() {
        LoadCounters.writeAndReport();
    }
}
