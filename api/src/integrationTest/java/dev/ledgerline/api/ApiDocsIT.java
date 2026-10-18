package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.ContractValidation;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * FR-1.30: the published docs are the committed contract, not something generated from
 * annotations. {@code /openapi.yaml} serves the file byte for byte and Swagger UI at {@code /docs}
 * is configured to read it; both are public.
 */
@AutoConfigureMockMvc
class ApiDocsIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void theContractIsServedByteForByte() throws Exception {
        MvcResult result = mockMvc.perform(get("/openapi.yaml"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] served = result.getResponse().getContentAsByteArray();
        byte[] committed = Files.readAllBytes(ContractValidation.specificationPath());

        assertTrue(new String(served, java.nio.charset.StandardCharsets.UTF_8).startsWith("openapi: 3.0.3"),
                "the served document is the OpenAPI contract");
        assertArrayEquals(committed, served, "the served bytes must be the committed openapi/ledgerline.yaml");
    }

    @Test
    void swaggerUiIsAtDocsAndPointsAtTheContract() throws Exception {
        // springdoc 3 serves the welcome redirect at the configured path and the UI itself under
        // /swagger-ui/**, and the UI reads its configuration from /v3/api-docs/swagger-config
        mockMvc.perform(get("/docs"))
                .andExpect(status().is3xxRedirection());

        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/v3/api-docs/swagger-config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("/openapi.yaml"));
    }
}
