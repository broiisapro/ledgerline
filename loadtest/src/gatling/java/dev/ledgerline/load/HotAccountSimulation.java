package dev.ledgerline.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.bodyString;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.util.Locale;

/**
 * The hot-account scenario (FR-1.28): every transfer moves between the same two seeded accounts at
 * 16 concurrent users for a minute. It exists to measure what contention costs under the configured
 * {@code ledgerline.ledger.concurrency}, so it has no throughput floor and no assertions; {@code after()} prints the observed conflict rate
 * as {@code RETRY RATE: conflicts=… retry_rate=…%} and the summary writer leaves
 * {@code build/reports/summary-hot-account.json} so a hot run never overwrites the published
 * transfer numbers.
 */
public class HotAccountSimulation extends Simulation {

    private static final String BASE_URL = System.getenv().getOrDefault("LEDGERLINE_LOAD_BASE_URL",
            "http://localhost:8080");
    private static final long SEED = Long.parseLong(System.getenv().getOrDefault("LEDGERLINE_LOAD_SEED", "42"));
    private static final boolean SHORT = LoadProfile.shortRun();
    private static final int USERS = SHORT ? 4 : 16;

    private final HttpProtocolBuilder protocol = http
            .baseUrl(BASE_URL)
            // Like TransferSimulation: without a shared pool every request opens its own TCP
            // connection, and the comparison would measure that instead of the contention.
            .shareConnections()
            .acceptHeader("application/json, application/problem+json")
            .contentTypeHeader("application/json");

    private final ScenarioBuilder hotAccount = scenario("hot-account")
            .feed(LoadAccounts.hotAccounts(SEED))
            .exec(http("transfer")
                    .post("/v1/ledger/transfers")
                    .header("Authorization", "Bearer " + LoadAccounts.requireApiKey())
                    .header("Idempotency-Key", session -> LoadProfile.idempotencyKey())
                    .body(StringBody(session -> """
                            {"from_account":"%s","to_account":"%s","amount_minor":%s,"currency":"CAD"}"""
                            .formatted(session.getString("from_account"), session.getString("to_account"),
                                    session.get("amount_minor"))))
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
        setUp(hotAccount.injectClosed(constantConcurrentUsers(USERS).during(SHORT ? 20 : 60)))
                .protocols(protocol);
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
