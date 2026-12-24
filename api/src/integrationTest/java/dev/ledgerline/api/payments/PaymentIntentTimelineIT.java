package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import dev.ledgerline.api.idempotency.MutableClock;
import dev.ledgerline.api.outbox.OutboxRelay;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookDispatcher;
import dev.ledgerline.api.webhooks.WebhookEndpointService;
import dev.ledgerline.core.CurrencyCode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.AfterEach;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Issue #90: one chronological timeline merging state transitions, processor attempts, the ledger
 * entries the intent references, webhook deliveries, refunds and disputes — contract-validated,
 * cursor-paged, tenant-scoped.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = "ledgerline.webhooks.allow-insecure-urls=true")
class PaymentIntentTimelineIT extends RefundTestBase {

    /**
     * The clock every Linux CI run has and macOS does not: the API writes instants with a nanosecond
     * tail, PostgreSQL keeps microseconds, and the merged timeline must still be chronological and
     * carry database-precision instants.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class NanosecondClockConfiguration {

        @Bean
        @Primary
        MutableClock nanosecondClock() {
            return new MutableClock(Instant.parse("2026-10-17T12:00:00.123456789Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MutableClock clock;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private WebhookDispatcher dispatcher;

    @Autowired
    private WebhookEndpointService endpoints;

    @Autowired
    private DSLContext dsl;

    private HttpServer stub;

    @AfterEach
    void stopStub() {
        if (stub != null) {
            stub.stop(0);
        }
    }

    @Test
    void theTimelineMergesEverythingInOrder() throws Exception {
        // the database is shared: events other tests left behind would fill the batch relayed below
        while (relay.relayBatch() > 0) {
            // until none is left
        }
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String endpointUrl = startStub();
        endpoints.create(merchant.merchantId(), endpointUrl, List.of("payment_intent.succeeded"),
                ApiVersion.LATEST);

        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        clock.advance(Duration.ofSeconds(1));
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        Refund refund = refunds.create(merchant.merchantId(), intentId, 2500L, "requested_by_customer");
        clock.advance(Duration.ofSeconds(1));
        neutralizePendingDeliveries();
        assertTrue(relay.relayBatch() >= 1, "the succeeded event must be fanned out");
        assertTrue(dispatcher.dispatchDue() >= 1, "the succeeded event must be delivered");

        String body = mockMvc.perform(get("/v1/payment_intents/{id}/timeline", intentId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andReturn().getResponse().getContentAsString();

        List<String> types = JsonPath.read(body, "$.data[*].type");
        List<String> transitions = JsonPath.read(body, "$.data[?(@.type == 'state_transition')].summary");
        List<String> attemptOutcomes = JsonPath.read(body, "$.data[?(@.type == 'processor_attempt')]"
                + ".processor_attempt.outcome");
        List<String> entryIds = JsonPath.read(body, "$.data[?(@.type == 'ledger_entry')].entry_id");
        List<String> deliveryIds = JsonPath.read(body, "$.data[?(@.type == 'webhook_delivery')]"
                + ".webhook_delivery_id");
        List<String> refundIds = JsonPath.read(body, "$.data[?(@.type == 'refund')].refund_id");

        assertTrue(types.containsAll(List.of("state_transition", "processor_attempt", "ledger_entry",
                "webhook_delivery", "refund")), "every source contributes: " + types);
        assertTrue(transitions.contains("requires_payment_method -> processing"), transitions.toString());
        assertTrue(transitions.contains("processing -> succeeded"), transitions.toString());
        assertTrue(transitions.contains("succeeded -> partially_refunded"), transitions.toString());
        assertEquals(List.of("approved"), attemptOutcomes);
        assertEquals(2, entryIds.size(), "the capture and the refund entries: " + entryIds);
        assertEquals(1, deliveryIds.size());
        assertEquals(List.of(refund.id()), refundIds);

        List<String> occurred = JsonPath.read(body, "$.data[*].occurred_at");
        for (int i = 1; i < occurred.size(); i++) {
            assertTrue(Instant.parse(occurred.get(i)).compareTo(Instant.parse(occurred.get(i - 1))) >= 0,
                    "the timeline is chronological: " + body);
        }
        for (String occurredAt : occurred) {
            assertEquals(0, Instant.parse(occurredAt).getNano() % 1_000,
                    "every timeline instant is the database's microsecond value: " + occurredAt);
        }

        // the state transition detail carries actor and reason, as the transition recorded them
        List<String> actors = JsonPath.read(body, "$.data[?(@.type == 'state_transition')]"
                + ".state_transition.actor");
        assertFalse(actors.isEmpty(), body);
        assertTrue(actors.stream().allMatch(Objects::nonNull), body);
        List<Integer> latencies = JsonPath.read(body, "$.data[?(@.type == 'processor_attempt')]"
                + ".processor_attempt.latency_ms");
        assertFalse(latencies.isEmpty(), body);
    }

    @Test
    void theTimelineIsCursorPagedWithoutRepeats() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        refunds.create(merchant.merchantId(), intentId, 2500L, "requested_by_customer");

        List<String> summaries = new ArrayList<>();
        String cursor = null;
        do {
            var request = get("/v1/payment_intents/{id}/timeline", intentId)
                    .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                    .param("limit", "2");
            if (cursor != null) {
                request = request.param("cursor", cursor);
            }
            String page = mockMvc.perform(request)
                    .andExpect(status().isOk())
                    .andExpect(ContractValidation.valid())
                    .andReturn().getResponse().getContentAsString();
            summaries.addAll(JsonPath.read(page, "$.data[*].summary"));
            cursor = JsonPath.read(page, "$.next_cursor");
        } while (cursor != null);

        assertTrue(summaries.size() >= 4, "several items walk across pages: " + summaries);
        assertEquals(summaries.size(), summaries.stream().distinct().count(),
                "no item may appear on two pages: " + summaries);

        // whole-timeline fetch and paged fetch agree
        String all = mockMvc.perform(get("/v1/payment_intents/{id}/timeline", intentId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("limit", "100"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertEquals(JsonPath.<List<String>>read(all, "$.data[*].summary"), summaries);
    }

    @Test
    void anotherMerchantsTimelineIsNotFound() throws Exception {
        AuthTestSupport.NewMerchant owner = AuthTestSupport.from(context).newMerchant();
        AuthTestSupport.NewMerchant stranger = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(owner, 10_000, CurrencyCode.CAD);

        mockMvc.perform(get("/v1/payment_intents/{id}/timeline", intentId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("not_found"));
    }

    /**
     * The test database is shared: whatever an earlier test class left pending would be claimed by
     * {@code dispatchDue()} too (some fixtures store secret blobs that cannot be decrypted), so
     * clear the queue before this test's own delivery is created.
     */
    private void neutralizePendingDeliveries() {
        dsl.update(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES)
                .set(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES.STATUS, "failed")
                .set(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT,
                        (java.time.OffsetDateTime) null)
                .where(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES.STATUS.eq("pending"))
                .execute();
    }

    private String startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/hook";
    }
}
