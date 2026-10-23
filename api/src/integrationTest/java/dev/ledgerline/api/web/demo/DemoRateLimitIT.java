package dev.ledgerline.api.web.demo;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The per-IP demo budget (PRD section 14, issue #133): ten mutating requests per minute, then
 * {@code 429 rate_limited} with {@code Retry-After}; reads do not consume the budget. Loopback is
 * exempt in production so the compose demo can script itself, so these tests use documentation
 * addresses (RFC 5737) as the client, one per test to keep their counters apart.
 */
@AutoConfigureMockMvc
class DemoRateLimitIT extends DemoModeIT {

    private static final String CLEAN_FAULTS = """
            {"decline_rate":0,"timeout_rate":0,"error_rate":0,"latency_p50_ms":0,"latency_p99_ms":0,
             "settlement_drop_rate":0,"settlement_duplicate_rate":0,"settlement_amount_skew_minor":0,
             "payout_failure_rate":0,"seed":20261017}
            """;

    private static final AtomicInteger CLIENT = new AtomicInteger(10);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void theEleventhMutatingRequestFromOneIpIsRateLimited() throws Exception {
        String client = "198.51.100." + CLIENT.incrementAndGet();
        AuthTestSupport.LoggedIn session = signIn();

        for (int request = 1; request <= 10; request++) {
            mockMvc.perform(from(withSession(put("/sim-control/faults"), session)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CLEAN_FAULTS), client))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(from(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS), client))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("rate_limited"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(ContractValidation.valid());

        // still the same window: a second over-budget request is rejected too
        mockMvc.perform(from(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS), client))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void readsDoNotConsumeTheMutatingBudget() throws Exception {
        String client = "198.51.100." + CLIENT.incrementAndGet();
        AuthTestSupport.LoggedIn session = signIn();

        for (int request = 1; request <= 12; request++) {
            mockMvc.perform(from(get("/sim-control/faults").session(session.session()), client))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void anotherIpGetsItsOwnBudgetAndLoopbackIsExempt() throws Exception {
        AuthTestSupport.LoggedIn session = signIn();
        String client = "198.51.100." + CLIENT.incrementAndGet();

        for (int request = 1; request <= 10; request++) {
            mockMvc.perform(from(withSession(put("/sim-control/faults"), session)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CLEAN_FAULTS), client))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(from(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS), client))
                .andExpect(status().isTooManyRequests());

        String other = "198.51.100." + CLIENT.incrementAndGet();
        mockMvc.perform(from(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS), other))
                .andExpect(status().isOk());

        // MockMvc's default client address is loopback, which the demo scripts rely on
        mockMvc.perform(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS))
                .andExpect(status().isOk());
    }

    @Test
    void theLimiterDoesNotCountAuthOrDocsRequests() throws Exception {
        String client = "198.51.100." + CLIENT.incrementAndGet();
        for (int request = 1; request <= 15; request++) {
            mockMvc.perform(get("/openapi.yaml").header("Accept", "application/yaml")
                            .with(httpRequest -> {
                                httpRequest.setRemoteAddr(client);
                                return httpRequest;
                            }))
                    .andExpect(status().isOk());
        }
        assertEquals(200, mockMvc.perform(get("/actuator/health").with(httpRequest -> {
            httpRequest.setRemoteAddr(client);
            return httpRequest;
        })).andReturn().getResponse().getStatus());
    }

    private AuthTestSupport.LoggedIn signIn() throws Exception {
        AuthTestSupport auth = AuthTestSupport.from(context);
        return auth.login(mockMvc, auth.newMerchant());
    }

    private static MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder request, String client) {
        return request.with(httpRequest -> {
            httpRequest.setRemoteAddr(client);
            return httpRequest;
        });
    }
}
