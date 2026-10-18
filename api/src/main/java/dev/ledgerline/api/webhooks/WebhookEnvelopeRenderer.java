package dev.ledgerline.api.webhooks;

import dev.ledgerline.api.versioning.ApiVersion;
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
 * <p>TODO(epic-03): an endpoint pinned to an older API version gets its payload rendered down the
 * transformer chain once agent-e's {@code ApiVersionRenderer} (#21) is merged; until then every
 * envelope carries the canonical (LATEST) object and says so in {@code api_version}. Tracked in the
 * Wave 01 handback.
 */
@Component
public class WebhookEnvelopeRenderer {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /** The exact bytes to sign and send; the object is stored canonically at {@link ApiVersion#LATEST}. */
    public byte[] render(String eventId, String type, String canonicalObject, Instant created) {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("id", eventId);
        envelope.put("type", type);
        envelope.put("api_version", ApiVersion.LATEST.value());
        envelope.put("created", DateTimeFormatter.ISO_INSTANT.format(created));
        ObjectNode data = JSON.createObjectNode();
        JsonNode object = JSON.readTree(canonicalObject);
        data.set("object", object);
        envelope.set("data", data);
        return JSON.writeValueAsBytes(envelope);
    }
}
