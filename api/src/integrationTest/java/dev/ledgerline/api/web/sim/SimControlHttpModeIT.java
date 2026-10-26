package dev.ledgerline.api.web.sim;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.sim.DemoClockRestorer;
import dev.ledgerline.api.sim.DemoClockStore;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.sim.SimClock;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * In HTTP processor mode {@code /sim-control/*} is a forwarding surface: the demo console's
 * faults and clock advances travel to the simulator service's {@code /sim/v1} (decisions K17,
 * K25), so the api's clock and the processor's move together without sharing a process.
 *
 * <p>A stub simulator on an ephemeral port stands in for the compose service, captures what the
 * api forwards and answers with recorded payloads, all without a database interaction on the sim
 * side. The real compose wiring is exercised in the PR's `docker compose` evidence.
 */
@AutoConfigureMockMvc
class SimControlHttpModeIT extends PostgresIT {

    private static final String FAULTS = """
            {"decline_rate":0.25,"timeout_rate":0,"error_rate":0,"latency_p50_ms":0,"latency_p99_ms":0,
             "settlement_drop_rate":0,"settlement_duplicate_rate":0,"settlement_amount_skew_minor":0,
             "payout_failure_rate":0.5,"seed":20261017}
            """;

    private static final StubSim SIM = startStub();
    private static final SinkStub SINK = SinkStub.start();

    @DynamicPropertySource
    static void demoModeInHttpProcessorMode(DynamicPropertyRegistry registry) {
        registry.add("ledgerline.sim.enabled", () -> true);
        registry.add("ledgerline.processor.mode", () -> "http");
        registry.add("ledgerline.processor.base-url", () -> "http://127.0.0.1:" + SIM.port());
        registry.add("ledgerline.sim.webhook-sink-url", () -> "http://127.0.0.1:" + SINK.port());
        // keep this extra application context cheap on the shared Testcontainers database
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 2);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Clock clock;

    @Autowired
    private DemoClockRestorer restorer;

    @Autowired
    private DemoClockStore persistedClock;

    @Autowired
    private DSLContext dsl;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private AuthTestSupport.LoggedIn session;

    @BeforeEach
    void signIn() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant();
        session = auth.login(mockMvc, merchant);
        SIM.setFaultsBody(FAULTS);
        SINK.clear();
    }

    @AfterEach
    void resetPersistedClock() {
        dsl.update(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK)
                .set(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK.SIMULATED_AT,
                        OffsetDateTime.now(ZoneOffset.UTC))
                .set(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK.OFFSET_MICROS, 0L)
                .execute();
    }

    @Test
    void httpModeHasNoEmbeddedEngineAndForwardsInstead() {
        assertTrue(context.getBeansOfType(dev.ledgerline.api.processor.EmbeddedProcessorEngine.class).isEmpty(),
                "HTTP mode's engine lives in the simulator service, so the api exposes no accessor");
    }

    @Test
    void faultsAreReadFromTheSimulatorService() throws Exception {
        mockMvc.perform(withSession(get("/sim-control/faults"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decline_rate").value(0.25))
                .andExpect(jsonPath("$.payout_failure_rate").value(0.5))
                .andExpect(jsonPath("$.seed").value(20261017));

        assertEquals("GET", SIM.lastMethod());
        assertEquals("/sim/v1/faults", SIM.lastPath());
    }

    @Test
    void faultsUpdatesAreForwardedToTheSimulatorService() throws Exception {
        String update = FAULTS.replace("\"decline_rate\":0.25", "\"decline_rate\":0.75");
        SIM.setFaultsBody(update);

        mockMvc.perform(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(update))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decline_rate").value(0.75));

        assertEquals("PUT", SIM.lastMethod());
        assertEquals("/sim/v1/faults", SIM.lastPath());
        assertEquals(0.75, SIM.lastFaults().get("decline_rate").doubleValue());
        assertEquals(0.5, SIM.lastFaults().get("payout_failure_rate").doubleValue());
    }

    @Test
    void clockAdvancesAreForwardedAndMoveTheLocalClock() throws Exception {
        Instant before = clock.instant();

        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":3600}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo_mode").value(true))
                .andExpect(ContractValidation.valid());

        assertEquals("POST", SIM.lastMethod());
        assertEquals("/sim/v1/clock/advance", SIM.lastPath());
        assertEquals(3600, SIM.lastAdvanceSeconds());
        assertTrue(clock.instant().isAfter(before.plus(Duration.ofMinutes(59))),
                "the api clock must move with the forwarded advance");
    }

    @Test
    void clockAdvancesMoveTheWebhookSinkVerificationClock() throws Exception {
        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":60}"))
                .andExpect(status().isOk());

        assertEquals("PUT", SINK.lastMethod(), "the sink's clock is set, not read");
        assertEquals("/config/clock", SINK.lastPath());
        Instant sinkNow = Instant.parse(SINK.lastBody().get("now").asString());
        assertTrue(!sinkNow.isBefore(clock.instant().minusSeconds(1)),
                "the sink is told the advanced api time, not wall time");
    }

    @Test
    void startupBringsTheSimulatorForwardToTheRestoredInstantOnlyWhenItIsBehind() throws Exception {
        SimClock simClock = (SimClock) clock;
        Instant floor = clock.instant().plus(Duration.ofDays(30));
        // the state a real advance writes: the instant and the offset that produced it
        persistedClock.save(floor, simClock.offset().plus(Duration.ofDays(30)));
        SIM.setClock(Instant.parse("2026-10-01T00:00:00Z"));
        long advancesBefore = SIM.advanceCalls();

        restorer.afterSingletonsInstantiated();

        assertTrue(!clock.instant().isBefore(floor), "the local clock restores the persisted floor");
        assertTrue(!SIM.clockNow().isBefore(floor),
                "the simulator is moved forward to the restored instant");
        assertTrue(SIM.advanceCalls() > advancesBefore, "the catch-up is a real advance call");

        // a second restore leaves a simulator that is already at or ahead of the instant alone
        SIM.setClock(clock.instant().plusSeconds(5));
        long advancesAfterFirst = SIM.advanceCalls();
        Instant simulatorAfterFirst = SIM.clockNow();
        restorer.afterSingletonsInstantiated();
        assertEquals(advancesAfterFirst, SIM.advanceCalls(),
                "a simulator that is already at or ahead of the restored instant is left alone");
        assertEquals(simulatorAfterFirst, SIM.clockNow());
    }

    private static StubSim startStub() {
        try {
            return new StubSim();
        } catch (IOException failure) {
            throw new IllegalStateException("cannot start the stub simulator", failure);
        }
    }

    /** A minimal {@code /sim/v1} that records the last request and answers with settable payloads. */
    private static final class StubSim {

        private final HttpServer server;
        private volatile String lastMethod;
        private volatile String lastPath;
        private volatile String lastBody = "";
        private volatile String faultsBody = FAULTS;
        private volatile Instant clockNow = Instant.parse("2026-10-17T12:00:00Z");
        private final java.util.concurrent.atomic.AtomicLong advanceCalls =
                new java.util.concurrent.atomic.AtomicLong();

        StubSim() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/sim/v1/faults", exchange -> {
                record(exchange, "/sim/v1/faults");
                String body = "PUT".equals(exchange.getRequestMethod()) ? lastBody : faultsBody;
                answer(exchange, 200, body);
            });
            server.createContext("/sim/v1/clock", exchange -> {
                record(exchange, "/sim/v1/clock");
                answer(exchange, 200, "{\"now\":\"" + DateTimeFormatter.ISO_INSTANT.format(clockNow) + "\"}");
            });
            server.createContext("/sim/v1/clock/advance", exchange -> {
                record(exchange, "/sim/v1/clock/advance");
                long seconds = lastAdvanceSeconds();
                clockNow = clockNow.plusSeconds(seconds);
                advanceCalls.incrementAndGet();
                answer(exchange, 200, "{\"now\":\"" + DateTimeFormatter.ISO_INSTANT.format(clockNow)
                        + "\",\"advanced_seconds\":" + seconds + "}");
            });
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        }

        int port() {
            return server.getAddress().getPort();
        }

        void setFaultsBody(String body) {
            faultsBody = body;
        }

        void setClock(Instant now) {
            clockNow = now;
        }

        Instant clockNow() {
            return clockNow;
        }

        long advanceCalls() {
            return advanceCalls.get();
        }

        String lastMethod() {
            return lastMethod;
        }

        String lastPath() {
            return lastPath;
        }

        /** The forwarded faults document as a parsed map, for field assertions. */
        java.util.Map<String, Number> lastFaults() {
            java.util.Map<String, Number> fields = new java.util.HashMap<>();
            var json = tools.jackson.databind.json.JsonMapper.builder().build();
            var node = json.readTree(lastBody);
            node.properties().forEach(entry -> fields.put(entry.getKey(), entry.getValue().asDouble()));
            return fields;
        }

        long lastAdvanceSeconds() {
            var json = tools.jackson.databind.json.JsonMapper.builder().build();
            return json.readTree(lastBody).get("duration_seconds").asLong();
        }

        private void record(com.sun.net.httpserver.HttpExchange exchange, String path) throws IOException {
            lastMethod = exchange.getRequestMethod();
            lastPath = path;
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void answer(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
                throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }

    /** The reference sink's control surface: records the last {@code /config/clock} call. */
    private static final class SinkStub {

        private final HttpServer server;
        private volatile String lastMethod;
        private volatile String lastPath;
        private volatile String lastBody = "{\"now\":\"1970-01-01T00:00:00Z\"}";

        static SinkStub start() {
            try {
                return new SinkStub();
            } catch (IOException failure) {
                throw new IllegalStateException("cannot start the stub webhook sink", failure);
            }
        }

        private SinkStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/config/clock", exchange -> {
                lastMethod = exchange.getRequestMethod();
                lastPath = "/config/clock";
                lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                byte[] bytes = "{\"configured\":true,\"offset_ms\":0}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        }

        int port() {
            return server.getAddress().getPort();
        }

        void clear() {
            lastMethod = null;
            lastPath = null;
            lastBody = "{\"now\":\"1970-01-01T00:00:00Z\"}";
        }

        String lastMethod() {
            return lastMethod;
        }

        String lastPath() {
            return lastPath;
        }

        tools.jackson.databind.JsonNode lastBody() {
            return tools.jackson.databind.json.JsonMapper.builder().build().readTree(lastBody);
        }
    }
}
