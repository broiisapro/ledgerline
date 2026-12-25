package dev.ledgerline.api.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.ProcessorEngine;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.SimHttpApp;
import dev.ledgerline.sim.rail.RailEngine;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The contract, run against the HTTP adapter and a real {@link SimHttpApp} on a random port. The
 * read timeout (1 s) is shorter than the simulator's hold (2 s), so an injected timeout really is
 * one. The API's database and security starters are on the test classpath, so they are switched off.
 */
class HttpRailClientTest extends RailClientContractTest {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    private static ConfigurableApplicationContext simulator;
    private static HttpRailClient client;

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
        URI baseUrl = URI.create("http://127.0.0.1:"
                + simulator.getEnvironment().getProperty("local.server.port", Integer.class));
        // the first calls pay for start-up work; do not let that look like a timeout
        RailClient warm = new HttpRailClient(baseUrl, CONNECT_TIMEOUT, Duration.ofSeconds(10));
        for (int call = 0; call < 3; call++) {
            warm.create(new RailClient.RailRequest("mr_warm", "mch_warm", "payer@example.test", 100,
                    CurrencyCode.CAD, null, Instant.parse("2026-10-17T13:00:00Z")), "warm-up-" + call);
        }
        client = new HttpRailClient(baseUrl, CONNECT_TIMEOUT, Duration.ofSeconds(1));
    }

    @AfterAll
    static void stopSimulator() {
        if (simulator != null) {
            simulator.close();
        }
    }

    @Test
    void anUnreachableRailIsUnknownForWritesAndThrowsForReads() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        RailClient unreachable = new HttpRailClient(URI.create("http://127.0.0.1:" + closedPort),
                CONNECT_TIMEOUT, Duration.ofSeconds(1));

        assertThat(unreachable.create(new RailClient.RailRequest("mr_1", "mch_1", "payer@example.test", 100,
                CurrencyCode.CAD, null, now()), "key"))
                .isEqualTo(new RailClient.CreateOutcome.Unknown("connect_error"));
        assertThat(unreachable.cancel("rail_1")).isEqualTo(new RailClient.CancelOutcome.Unknown("connect_error"));
        assertThatThrownBy(() -> unreachable.lookup("key")).isInstanceOf(RailClientException.class);
        assertThatThrownBy(() -> unreachable.settlement(LocalDate.of(2026, 10, 17)))
                .isInstanceOf(RailClientException.class);
    }

    @Override
    protected RailClient client() {
        return client;
    }

    @Override
    protected SimulatedPayer payer() {
        return client.payer();
    }

    @Override
    protected RailEngine rail() {
        return simulator.getBean(RailEngine.class);
    }

    @Override
    protected void faults(FaultInjection faults) {
        simulator.getBean(ProcessorEngine.class).updateFaults(faults);
    }

    @Override
    protected Instant now() {
        return simulator.getBean(SimClock.class).instant();
    }

    @Override
    protected void advanceClock(Duration amount) {
        simulator.getBean(SimClock.class).advance(amount);
    }
}
