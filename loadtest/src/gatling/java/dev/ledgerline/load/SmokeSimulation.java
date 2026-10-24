package dev.ledgerline.load;

import static io.gatling.javaapi.core.CoreDsl.atOnceUsers;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;

/**
 * The toolchain smoke test of the load suite: one virtual user hits {@code GET /actuator/health}
 * of {@code LEDGERLINE_LOAD_BASE_URL} (default {@code http://localhost:8081}, the processor-sim
 * app) and the run fails unless the endpoint answers 200. Because {@code writeLoadSummary} is a
 * finalizer of {@code gatlingRun}, this simulation also proves the summary writer end to end.
 *
 * <pre>
 *   ./gradlew :processor-sim:bootRun
 *   ./gradlew :loadtest:gatlingRun --simulation=dev.ledgerline.load.SmokeSimulation
 * </pre>
 */
public class SmokeSimulation extends Simulation {

    private static final String BASE_URL = System.getenv().getOrDefault("LEDGERLINE_LOAD_BASE_URL",
            "http://localhost:8081");

    private final HttpProtocolBuilder protocol = http
            .baseUrl(BASE_URL)
            .acceptHeader("application/json");

    private final ScenarioBuilder smoke = scenario("smoke")
            .exec(http("health")
                    .get("/actuator/health")
                    .check(status().is(200)));

    {
        setUp(smoke.injectOpen(atOnceUsers(1)))
                .protocols(protocol)
                .assertions(global().failedRequests().count().is(0L));
    }

    /** A smoke run clears the previous run's reports so its summary never reuses stale numbers. */
    @Override
    public void before() {
        LoadCounters.reset();
    }

    @Override
    public void after() {
        LoadCounters.writeAndReport();
    }
}
