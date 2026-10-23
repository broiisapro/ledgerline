package dev.ledgerline.api.web.demo;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.USERS;
import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.util.ArrayList;
import java.util.List;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Demo epoch rotation (PRD section 14, issue #133): a reset creates a new merchant, seeds it
 * deterministically, moves the canonical demo login to it, and leaves every earlier epoch and
 * every journal row in place.
 */
@AutoConfigureMockMvc
class DemoResetIT extends DemoModeIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private ObjectMapper json;

    @Test
    void resetCyclesTheDemoLoginWithoutDeletingOrUpdatingJournalRows() throws Exception {
        AuthTestSupport auth = AuthTestSupport.from(context);
        AuthTestSupport.NewMerchant operator = auth.newMerchant();
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, operator);

        long entriesBefore = count("journal_entries");
        long postingsBefore = count("postings");

        MvcResult firstCall = mockMvc.perform(withSession(post("/sim-control/demo/reset"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(DEMO_EMAIL))
                .andExpect(jsonPath("$.seeded_payment_intents").value(4))
                .andExpect(ContractValidation.valid())
                .andReturn();
        JsonNode first = json.readTree(firstCall.getResponse().getContentAsString());
        String firstMerchant = first.get("merchant_id").stringValue();
        assertTrue(first.get("previous_merchant_id").isNull(), "the first reset replaces no epoch");

        List<String> firstEpoch = seedFingerprint(firstMerchant);
        assertEquals(4, firstEpoch.size());
        assertEquals(3, firstEpoch.stream().filter(row -> row.endsWith("|succeeded")).count());
        assertEquals(1, firstEpoch.stream().filter(row -> row.endsWith("|failed")).count());

        // the session switched to the new merchant: the dashboard now lists the seeded payments
        JsonNode listing = getJson(withSession(get("/v1/payment_intents"), session));
        assertEquals(4, listing.get("data").size());

        MvcResult secondCall = mockMvc.perform(withSession(post("/sim-control/demo/reset"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previous_merchant_id").value(firstMerchant))
                .andExpect(ContractValidation.valid())
                .andReturn();
        String secondMerchant = json.readTree(secondCall.getResponse().getContentAsString())
                .get("merchant_id").stringValue();
        assertNotEquals(firstMerchant, secondMerchant);

        assertEquals(firstEpoch, seedFingerprint(secondMerchant), "a reset seeds the same deterministic slice");
        assertEquals(4, merchantPayments(firstMerchant), "the older epoch keeps its own data");
        assertEquals(4, merchantPayments(secondMerchant));

        assertTrue(count("journal_entries") > entriesBefore, "the new epoch adds entries");
        assertTrue(count("postings") > postingsBefore, "the new epoch adds postings");
        assertEquals(1, dsl.fetchCount(MERCHANTS, MERCHANTS.ID.eq(firstMerchant)), "the old merchant still exists");
        assertEquals(1, dsl.fetchCount(MERCHANTS, MERCHANTS.ID.eq(secondMerchant)));

        // the canonical login resolves to the newest epoch; the older demo user was retired by email
        assertEquals(1, dsl.fetchCount(USERS, USERS.EMAIL.eq(DEMO_EMAIL)));
        assertEquals(1, dsl.fetchCount(USERS, USERS.EMAIL.like("demo+retired-%@ledgerline.test")),
                "only the epoch that was current before the second reset was retired");

        AuthTestSupport.LoggedIn fresh = auth.login(mockMvc,
                new AuthTestSupport.NewMerchant(MerchantId.of(secondMerchant), DEMO_EMAIL, DEMO_PASSWORD, ""));
        mockMvc.perform(get("/auth/me").session(fresh.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchant.id").value(secondMerchant));
    }

    private JsonNode getJson(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request)
            throws Exception {
        MvcResult result = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    private List<String> seedFingerprint(String merchantId) {
        List<String> rows = new ArrayList<>(dsl
                .select(PAYMENT_INTENTS.AMOUNT_MINOR, PAYMENT_INTENTS.CURRENCY, PAYMENT_INTENTS.STATUS)
                .from(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.MERCHANT_ID.eq(merchantId))
                .fetch(record -> record.get(PAYMENT_INTENTS.AMOUNT_MINOR) + "|"
                        + record.get(PAYMENT_INTENTS.CURRENCY) + "|" + record.get(PAYMENT_INTENTS.STATUS)));
        rows.sort(String::compareTo);
        return rows;
    }

    private int merchantPayments(String merchantId) {
        return dsl.fetchCount(PAYMENT_INTENTS, PAYMENT_INTENTS.MERCHANT_ID.eq(merchantId));
    }

    private long count(String table) {
        return dsl.fetchCount(org.jooq.impl.DSL.table(org.jooq.impl.DSL.name(table)));
    }
}
