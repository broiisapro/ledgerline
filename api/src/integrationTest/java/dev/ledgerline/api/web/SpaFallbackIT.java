package dev.ledgerline.api.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The SPA fallback (decision K6): client-side dashboard routes forward to {@code /index.html},
 * while the API's own prefixes are never swallowed into an HTML page — a missing {@code /v1} path
 * stays a problem+json document, and the actuator and the simulator controls keep their answers.
 */
@AutoConfigureMockMvc
class SpaFallbackIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void clientSideRoutesForwardToTheDashboardIndex() throws Exception {
        mockMvc.perform(get("/payments"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/index.html"));
        mockMvc.perform(get("/payment-detail/pi_0123456789"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/index.html"));
        mockMvc.perform(get("/"))
                .andExpect(forwardedUrl("/index.html"));
    }

    @Test
    void apiPathsAreNeverForwardedToTheDashboard() throws Exception {
        mockMvc.perform(get("/v1/definitely_not_a_path"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"))
                .andExpect(forwardedUrl(null));
        mockMvc.perform(get("/auth/definitely_not_a_path"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.code").value("not_implemented"))
                .andExpect(forwardedUrl(null));
    }

    @Test
    void simulatorControlsAre404WhenDemoModeIsOff() throws Exception {
        mockMvc.perform(get("/sim-control/faults"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(forwardedUrl(null));
    }

    @Test
    void theActuatorAndThePublishedDocsKeepTheirAnswers() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl(null));
        mockMvc.perform(get("/openapi.yaml"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl(null));
    }
}
