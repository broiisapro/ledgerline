package dev.ledgerline.api.support;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.test.web.servlet.ResultMatcher;

/**
 * Validates a MockMvc exchange — request and response — against the committed contract
 * ({@code openapi/ledgerline.yaml}) with the Atlassian OpenAPI validator, so a controller that
 * drifts from the spec fails its own test instead of a downstream consumer (FR-1.23).
 *
 * <p>Both directions are checked: the request must match the operation's parameters, request body
 * schema and required headers (including {@code Idempotency-Key} on mutating {@code POST}s), and
 * the response must match the documented status and schema. A response status the operation does
 * not document is a violation, so tests should use this on real responses, not on the transitional
 * {@code 501} stubs.
 *
 * <p>Usage:
 *
 * <pre>{@code
 * mockMvc.perform(post("/v1/ledger/transfers")
 *                 .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
 *                 .header("Idempotency-Key", "ik_test_1")
 *                 .contentType(MediaType.APPLICATION_JSON)
 *                 .content("{\"from\":\"...\",\"to\":\"...\",\"amount_minor\":100}"))
 *         .andExpect(status().isCreated())
 *         .andExpect(ContractValidation.valid());
 * }</pre>
 *
 * <p>The spec is located by walking up from the test's working directory to the repository root, so
 * the same class works from the Gradle {@code api} project and from an IDE run.
 */
public final class ContractValidation {

    private static final OpenApiInteractionValidator VALIDATOR = OpenApiInteractionValidator
            .createForSpecificationUrl(specificationPath().toUri().toString())
            .build();

    private ContractValidation() {
    }

    /**
     * A matcher that fails the test when the request or the response violates the contract, and
     * records the matched operation for {@link ContractCoverage} once the exchange is valid.
     */
    public static ResultMatcher valid() {
        return ContractCoverage.recording(OpenApiValidationMatchers.openApi().isValid(VALIDATOR));
    }

    /** The committed contract file, for tests that need the spec's own examples. */
    public static Path specificationPath() {
        Path directory = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = directory; candidate != null; candidate = candidate.getParent()) {
            Path spec = candidate.resolve("openapi/ledgerline.yaml");
            if (Files.exists(spec)) {
                return spec;
            }
        }
        throw new IllegalStateException("openapi/ledgerline.yaml not found above " + directory);
    }
}
