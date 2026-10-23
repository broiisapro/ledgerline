package dev.ledgerline.api.web.demo;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Outside demo mode the rate limit does not exist (PRD section 14, issue #133): thirteen mutating
 * API calls from the same non-loopback address all reach their controllers. Demo mode is off in
 * this class, which is the API's default configuration.
 */
@AutoConfigureMockMvc
class DemoRateLimitDisabledIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void noDemoBudgetAppliesWhenDemoModeIsOff() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        for (int request = 1; request <= 13; request++) {
            mockMvc.perform(post("/v1/payment_intents")
                            .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                            .header("Idempotency-Key", "ik_demo_off_" + request + "_" + System.nanoTime())
                            .contentType(MediaType.APPLICATION_JSON)
                            .with(httpRequest -> {
                                httpRequest.setRemoteAddr("203.0.113.17");
                                return httpRequest;
                            })
                            .content("{\"amount_minor\":100,\"currency\":\"CAD\"}"))
                    .andExpect(status().isCreated());
        }
    }
}
