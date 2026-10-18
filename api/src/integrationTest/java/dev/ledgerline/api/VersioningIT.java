package dev.ledgerline.api;

import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.versioning.ApiVersionRenderer;
import dev.ledgerline.testkit.VersionProbeController;
import java.io.Reader;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * FR-1.21: the canonical (LATEST) representation is rendered down to the request's version by one
 * shared chain — the HTTP response advice and {@link ApiVersionRenderer} must agree, list responses
 * transform element-wise, and problem+json bodies never change.
 *
 * <p>The canonical object under test is the contract's own {@code PaymentIntent} example, read from
 * {@code openapi/ledgerline.yaml}, so the expected old-version JSON is the spec's, not a fixture
 * that could drift from it.
 */
@AutoConfigureMockMvc
class VersioningIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ApiVersionRenderer renderer;

    @Autowired
    private ObjectMapper json;

    private AuthTestSupport.NewMerchant merchant;
    private JsonNode specExample;

    @BeforeEach
    void provisionMerchant() throws Exception {
        merchant = AuthTestSupport.from(context).newMerchant();
        specExample = specPaymentIntentExample();
    }

    @Test
    void theSpecsPaymentIntentExampleRendersUnderBothVersions() {
        assertEquals(specExample, renderer.render("PaymentIntent", specExample, ApiVersion.LATEST),
                "LATEST is the canonical representation and must not change");

        JsonNode old = renderer.render("PaymentIntent", specExample, ApiVersion.V_2026_11_01);
        assertEquals(expectedOldVersion(specExample), old,
                "2026-11-01 renders timestamps as Unix seconds and refunds as amount_refunded_minor");
    }

    @Test
    void theHttpPathEqualsTheRendererOutput() throws Exception {
        MvcResult canonical = mockMvc.perform(get("/v1/test/version/payment-intent")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(specExample, json.readTree(canonical.getResponse().getContentAsString()),
                "without a version header the response is the canonical object");

        MvcResult versioned = mockMvc.perform(get("/v1/test/version/payment-intent")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isOk())
                .andReturn();
        // compare parsed JSON with parsed JSON: a node built in memory holds LongNode for epoch
        // seconds while the parser produces IntNode when the value fits, and JsonNode.equals is
        // type-strict even though the JSON is identical
        JsonNode rendered = renderer.render("PaymentIntent", specExample, ApiVersion.V_2026_11_01);
        assertEquals(json.readTree(rendered.toString()),
                json.readTree(versioned.getResponse().getContentAsString()),
                "the HTTP advice and the renderer must produce identical representations");
    }

    @Test
    void listResponsesAreTransformedElementWise() throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/test/version/payment-intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode page = json.readTree(result.getResponse().getContentAsString());
        JsonNode data = page.get("data");
        assertEquals(2, data.size());
        for (JsonNode element : data) {
            assertTrue(element.get("created_at").isNumber(), "every element's timestamps are converted");
            assertEquals(Instant.parse("2026-10-17T14:03:21Z").getEpochSecond(), element.get("created_at").asLong());
            assertEquals(2500, element.get("amount_refunded_minor").asLong());
            assertFalse(element.has("refunds"));
        }
    }

    @Test
    void problemBodiesAreNotTransformed() throws Exception {
        mockMvc.perform(get("/v1/test/version/failure")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://ledgerline.test/problems/not_found"))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.request_id", startsWith("req_")));
    }

    /** The 2026-11-01 representation of a canonical object, derived exactly as the transformer does. */
    private static JsonNode expectedOldVersion(JsonNode canonical) {
        ObjectNode expected = (ObjectNode) canonical.deepCopy();
        long totalMinor = expected.get("refunds").get("total_minor").longValue();
        expected.remove("refunds");
        expected.put("amount_refunded_minor", totalMinor);
        expected.put("created_at", Instant.parse("2026-10-17T14:03:21Z").getEpochSecond());
        expected.put("updated_at", Instant.parse("2026-10-17T14:06:00Z").getEpochSecond());
        return expected;
    }

    @SuppressWarnings("unchecked")
    private JsonNode specPaymentIntentExample() throws Exception {
        try (Reader reader = Files.newBufferedReader(ContractValidation.specificationPath())) {
            Map<String, Object> spec = new Yaml().load(reader);
            Map<String, Object> operation = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec
                    .get("paths")).get("/v1/payment_intents/{id}")).get("get");
            Map<String, Object> responses = (Map<String, Object>) operation.get("responses");
            Map<String, Object> ok = (Map<String, Object>) responses.get("200");
            Map<String, Object> content = (Map<String, Object>) ok.get("content");
            Map<String, Object> applicationJson = (Map<String, Object>) content.get("application/json");
            Map<String, Object> examples = (Map<String, Object>) applicationJson.get("examples");
            Map<String, Object> succeeded = (Map<String, Object>) examples.get("succeeded");
            return json.valueToTree(succeeded.get("value"));
        }
    }

    @TestConfiguration
    static class VersionProbes {

        @Bean
        VersionProbeController versionProbeController() {
            return new VersionProbeController();
        }
    }
}
