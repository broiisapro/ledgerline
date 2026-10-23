package dev.ledgerline.api.web.demo;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The embedded demo sink (PRD section 14, issue #134): a webhook POST is accepted without a
 * session or CSRF token (senders have neither) and the delivery list stays session-only. It is
 * demo tooling, so it lives outside {@code /v1} and outside the committed contract.
 */
@AutoConfigureMockMvc
// Last demo-mode class in the suite: close the shared demo context here so its pool is released
// before the remaining contexts are created (the suite caches many contexts on one Testcontainers
// database, decision K28). No later test reuses it.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DemoWebhookSinkIT extends DemoModeIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void webhookPostsNeedNoSessionAndTheDeliveryListDoes() throws Exception {
        mockMvc.perform(post("/demo/webhook-sink")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("webhook-id", "evt_sink_test_1")
                        .header("webhook-timestamp", "1790000000")
                        .header("webhook-signature", "v1,dGVzdA==")
                        .content("{\"id\":\"evt_sink_test_1\",\"type\":\"payment_intent.succeeded\"}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/demo/webhook-sink/received"))
                .andExpect(status().isUnauthorized());

        AuthTestSupport auth = AuthTestSupport.from(context);
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, auth.newMerchant());
        mockMvc.perform(get("/demo/webhook-sink/received").session(session.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveries[0].webhook_id").value("evt_sink_test_1"))
                .andExpect(jsonPath("$.deliveries[0].signature_present").value(true))
                .andExpect(jsonPath("$.deliveries[0].verified").value(false))
                .andExpect(jsonPath("$.deliveries[0].body").value(
                        "{\"id\":\"evt_sink_test_1\",\"type\":\"payment_intent.succeeded\"}"));
    }
}
