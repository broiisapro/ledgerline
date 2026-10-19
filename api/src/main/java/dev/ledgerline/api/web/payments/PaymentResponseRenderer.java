package dev.ledgerline.api.web.payments;

import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.versioning.ApiVersionRenderer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Renders a payments response to the exact bytes to send and store. Managed idempotency needs the
 * bytes <em>inside</em> the handler's final transaction (decision K12), while the version advice
 * runs after the handler returns, so a managed handler renders the response itself with the same
 * mapper the advice uses: {@code valueToTree} with the application's mapper, then the shared
 * {@link ApiVersionRenderer} chain, then the tree to bytes. A stored replay is therefore the
 * byte-identical response the first request sent, already at the request's API version.
 */
@Component
public class PaymentResponseRenderer {

    private final ObjectMapper json;
    private final ApiVersionRenderer renderer;

    public PaymentResponseRenderer(ObjectMapper json, ApiVersionRenderer renderer) {
        this.json = json;
        this.renderer = renderer;
    }

    /** The bytes of {@code response} rendered at {@code version}. */
    public byte[] render(String objectType, Object response, ApiVersion version) {
        JsonNode canonical = json.valueToTree(response);
        return json.writeValueAsBytes(renderer.render(objectType, canonical, version));
    }
}
