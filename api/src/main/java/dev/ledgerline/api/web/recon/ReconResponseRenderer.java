package dev.ledgerline.api.web.recon;

import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.versioning.ApiVersionRenderer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Renders a reconciliation response to the exact bytes to send and store. The create endpoint is
 * idempotency-managed (decision K12): the bytes must be produced inside the handler's final
 * transaction, before the post-handler version advice runs, so the handler renders the response
 * itself with the application's mapper and the shared version chain — a stored replay is therefore
 * byte-identical to the first response, already at the request's API version.
 */
@Component
public class ReconResponseRenderer {

    private final ObjectMapper json;
    private final ApiVersionRenderer renderer;

    public ReconResponseRenderer(ObjectMapper json, ApiVersionRenderer renderer) {
        this.json = json;
        this.renderer = renderer;
    }

    /** The bytes of {@code response} rendered at {@code version}. */
    public byte[] render(String objectType, Object response, ApiVersion version) {
        JsonNode canonical = json.valueToTree(response);
        return json.writeValueAsBytes(renderer.render(objectType, canonical, version));
    }
}
