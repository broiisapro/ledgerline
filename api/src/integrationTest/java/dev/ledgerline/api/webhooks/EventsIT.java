package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.time.Clock;
import java.util.Map;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Contract-validated integration tests for {@code /v1/events} (FR-1.20): the feed is exactly what
 * the outbox committed, newest first, filterable by type and aggregate, rendered at the request's
 * API version, and scoped to the authenticated merchant.
 */
@AutoConfigureMockMvc
class EventsIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private Clock clock;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private EventPublisher publisher;

    @Test
    void eventsAreListedNewestFirstAndCanBeFiltered() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String first = publish(merchant.merchantId(), "payment_intent.succeeded");
        String second = publish(merchant.merchantId(), "refund.succeeded");

        mockMvc.perform(get("/v1/events")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data[0].id").value(second))
                .andExpect(jsonPath("$.data[0].type").value("refund.succeeded"))
                .andExpect(jsonPath("$.data[0].api_version").value("2027-02-01"))
                .andExpect(jsonPath("$.data[0].created").exists())
                .andExpect(jsonPath("$.data[0].data.object.amount_minor").value(1000))
                .andExpect(jsonPath("$.data[1].id").value(first));

        mockMvc.perform(get("/v1/events")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("type", "payment_intent.succeeded"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(first));

        String aggregateId = dsl.select(OUTBOX_EVENTS.AGGREGATE_ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.ID.eq(second))
                .fetchOne(OUTBOX_EVENTS.AGGREGATE_ID);
        mockMvc.perform(get("/v1/events")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("aggregate_id", aggregateId))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(second));
    }

    @Test
    void oneEventIsFetchedByIdAndAnotherMerchantsIsNotFound() throws Exception {
        AuthTestSupport.NewMerchant owner = AuthTestSupport.from(context).newMerchant();
        AuthTestSupport.NewMerchant stranger = AuthTestSupport.from(context).newMerchant();
        String eventId = publish(owner.merchantId(), "payment_intent.succeeded");

        mockMvc.perform(get("/v1/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, owner.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.id").value(eventId))
                .andExpect(jsonPath("$.data.object.id", startsWith("pi_")));

        mockMvc.perform(get("/v1/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));
    }

    @Test
    void eventsRenderAtTheRequestedApiVersion() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String eventId = publish(merchant.merchantId(), "payment_intent.succeeded");

        // the committed contract documents the LATEST representation (RFC 3339 timestamps); the
        // legacy version's Unix-second timestamps are FR-1.21 behaviour, so this call is asserted
        // structurally instead of through the contract validator
        mockMvc.perform(get("/v1/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.api_version").value("2026-11-01"))
                .andExpect(jsonPath("$.created").isNumber())
                .andExpect(jsonPath("$.data.object.created_at").isNumber())
                .andExpect(jsonPath("$.data.object.amount_minor").value(1000));

        mockMvc.perform(get("/v1/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2027-02-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.api_version").value("2027-02-01"))
                .andExpect(jsonPath("$.created").isString())
                .andExpect(jsonPath("$.data.object.created_at").isString());
    }

    @Test
    void theFeedIsCursorPaged() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        publish(merchant.merchantId(), "payment_intent.succeeded");
        String newest = publish(merchant.merchantId(), "refund.succeeded");

        MvcResult firstPage = mockMvc.perform(get("/v1/events")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data[0].id").value(newest))
                .andExpect(jsonPath("$.next_cursor").isNotEmpty())
                .andReturn();
        String cursor = com.jayway.jsonpath.JsonPath.read(firstPage.getResponse().getContentAsString(),
                "$.next_cursor");

        mockMvc.perform(get("/v1/events")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("limit", "1")
                        .param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(org.hamcrest.Matchers.not(newest)));
    }

    private String publish(MerchantId merchant, String type) {
        String aggregateId = ids.next("pi");
        transactions.inTransaction(() -> publisher.publish(new DomainEvent(type, "payment_intent", aggregateId,
                merchant, Map.of("id", aggregateId, "amount_minor", 1000, "state", "succeeded",
                        "created_at", "2026-10-17T14:03:21Z"),
                clock.instant())));
        return dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId))
                .fetchOne(OUTBOX_EVENTS.ID);
    }
}
