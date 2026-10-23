package dev.ledgerline.api.web.sim;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * With demo mode off (the default), no simulator-control surface exists at all: the read paths
 * answer {@code 404 not_found}, and a mutating path never reaches routing because the API's
 * ordinary CSRF rule rejects it first ({@code 403 csrf_token_invalid}) — either way a plain
 * deployment exposes nothing of the console (FR-1.29, decision K14).
 */
@AutoConfigureMockMvc
class SimControlDisabledIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void everySimulatorControlPathIs404() throws Exception {
        mockMvc.perform(get("/sim-control/clock"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mockMvc.perform(get("/sim-control/faults"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mockMvc.perform(post("/sim-control/clock/advance")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":60}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));

        mockMvc.perform(post("/sim-control/settlement/run")
                        .header("X-CSRF-Token", "irrelevant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement_date\":\"2026-10-17\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));
    }
}
