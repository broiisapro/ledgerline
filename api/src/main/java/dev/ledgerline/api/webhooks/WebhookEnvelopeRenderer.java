package dev.ledgerline.api.webhooks;

import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.versioning.ApiVersionRenderer;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Renders the webhook envelope {@code {id, type, api_version, created, data: {object}}} (FR-1.20,
 * the contract's {@code WebhookEventEnvelope}).
 *
 * <p>The object is stored canonically at {@link ApiVersion#LATEST}; an endpoint pinned to an older
 * version has the whole envelope rendered down the shared transformer chain by
 * {@link ApiVersionRenderer} (FR-1.21), so a webhook and the event feed's JSON for the same object
 * and version are byte-identical representations.
 */
@Component
public class WebhookEnvelopeRenderer {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final ApiVersionRenderer renderer;

    public WebhookEnvelopeRenderer(ApiVersionRenderer renderer) {
        this.renderer = renderer;
    }

    /** The exact bytes to sign and send, at {@code version}. */
    public byte[] render(String eventId, String type, String canonicalObject, Instant created, ApiVersion version) {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("id", eventId);
        envelope.put("type", type);
        envelope.put("api_version", version.value());
        envelope.put("created", DateTimeFormatter.ISO_INSTANT.format(created));
        ObjectNode data = JSON.createObjectNode();
        JsonNode object = JSON.readTree(canonicalObject);
        data.set("object", object);
        envelope.set("data", data);
        return JSON.writeValueAsBytes(renderer.render("Event", envelope, version));
    }
}
