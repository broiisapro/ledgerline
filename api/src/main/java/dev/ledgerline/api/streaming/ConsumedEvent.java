package dev.ledgerline.api.streaming;

import java.time.Instant;
import tools.jackson.databind.JsonNode;

/**
 * One event from a topic.
 *
 * @param key the aggregate the event belongs to; events with the same key arrive in order
 * @param created when the event happened, in business time
 * @param object the event's {@code data.object}
 */
public record ConsumedEvent(String id, String type, String key, Instant created, JsonNode object) {
}
