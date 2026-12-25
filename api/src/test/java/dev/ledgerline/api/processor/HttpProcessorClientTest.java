package dev.ledgerline.api.processor;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.SimHttpApp;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The contract, run against the HTTP adapter with a real {@link SimHttpApp} on a random port. The
 * app's config is pinned ({@code sim-contract-test.yaml}: clock start, small delays, a 2s timeout
 * hold) and the JDK/JPA autoconfigurations are excluded because the api's test classpath also
 * carries the database and security starters.
 *
 * <p>The adapter's read timeout (1 s) stays below the simulator's timeout hold (2 s), so the
 * timeout card looks like a timeout to the caller while the simulator records the charge; the
 * server is pre-warmed so a cold dispatch cannot masquerade as a timeout. The margin also has to
 * survive a loaded CI runner (decision K27: one core, shared with the agents), where the previous
 * 250 ms budget timed out ordinary calls.
 */
class HttpProcessorClientTest extends ProcessorClientContractTest {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);

    private static ConfigurableApplicationContext simulator;
    private static SimClock clock;
    private static ProcessorClient client;

    @BeforeAll
    static void startSimulator() {
        simulator = new SpringApplicationBuilder(SimHttpApp.class).run(
                "--server.port=0",
                "--spring.config.location=classpath:/sim-contract-test.yaml",
                "--spring.autoconfigure.exclude="
                        + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "org.springframework.boot.jooq.autoconfigure.JooqAutoConfiguration,"
                        + "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration,"
                        + "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration,"
                        + "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration,"
                        + "org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration,"
                        + "org.springframework.boot.security.autoconfigure.actuate.web.servlet."
                        + "ManagementWebSecurityAutoConfiguration");
        clock = simulator.getBean(SimClock.class);
        Integer port = simulator.getEnvironment().getProperty("local.server.port", Integer.class);
        URI baseUrl = URI.create("http://127.0.0.1:" + port);
        warmUp(baseUrl);
        client = new HttpProcessorClient(baseUrl, Duration.ofSeconds(2), READ_TIMEOUT);
    }

    @AfterAll
    static void stopSimulator() {
        if (simulator != null) {
            simulator.close();
        }
    }

    /** A few generous-timeout calls so the first test does not pay for cold dispatch. */
    private static void warmUp(URI baseUrl) {
        ProcessorClient warm = new HttpProcessorClient(baseUrl, Duration.ofSeconds(2), Duration.ofSeconds(5));
        for (int i = 0; i < 3; i++) {
            warm.charge(new ProcessorClient.ChargeRequest("pi_warm_" + i, 100, CurrencyCode.CAD,
                    "pm_test_visa", null, Map.of()), "warm-up-" + i);
        }
    }

    @Override
    protected ProcessorClient client() {
        return client;
    }

    @Override
    protected void advanceClock(Duration amount) {
        clock.advance(amount);
    }
}
