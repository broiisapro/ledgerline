package dev.ledgerline.api.versioning;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Renders the canonical {@link ApiVersion#V_2027_02_01} representation down to
 * {@link ApiVersion#V_2026_11_01} (FR-1.21).
 *
 * <p>Two differences define the older version:
 *
 * <ul>
 *   <li>every RFC 3339 timestamp becomes Unix seconds (an integer), for every object type the
 *       contract defines with timestamps — the field names are taken from the spec's
 *       {@code format: date-time} properties, not guessed;
 *   <li>a payment intent's {@code refunds: {total_minor, count}} becomes
 *       {@code amount_refunded_minor}.
 * </ul>
 *
 * <p>The walk is structural (any object in the tree), so a list response is transformed
 * element-wise by the same code path as a single object. Values under a timestamp field name that
 * do not parse as an instant are left alone rather than failing the response.
 */
@Component
public class V20270201To20261101 implements ResponseTransformer {

    /** Every property the contract declares with {@code format: date-time}. */
    private static final Set<String> TIMESTAMP_FIELDS = Set.of(
            "as_of", "attempted_at", "captured_at", "checked_at", "completed_at", "created", "created_at",
            "decided_at", "delivered_at", "effective_at", "expires_at", "last_used_at", "next_attempt_at", "now",
            "occurred_at", "paid_at", "previous_secret_expires_at", "released_at", "resolved_at", "revoked_at",
            "rolled_at", "started_at", "updated_at");

    private static final String REFUNDS = "refunds";
    private static final String TOTAL_MINOR = "total_minor";
    private static final String AMOUNT_REFUNDED_MINOR = "amount_refunded_minor";

    @Override
    public ApiVersion from() {
        return ApiVersion.V_2027_02_01;
    }

    @Override
    public ApiVersion to() {
        return ApiVersion.V_2026_11_01;
    }

    @Override
    public JsonNode down(String objectType, JsonNode canonical) {
        return convert(canonical);
    }

    private static JsonNode convert(JsonNode node) {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            collapseRefundSummary(object);
            for (String name : object.propertyStream().map(java.util.Map.Entry::getKey).toList()) {
                JsonNode value = object.get(name);
                if (TIMESTAMP_FIELDS.contains(name) && value != null && value.isString()) {
                    convertTimestamp(object, name, value.textValue());
                } else if (value != null) {
                    convert(value);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                convert(element);
            }
        }
        return node;
    }

    private static void collapseRefundSummary(ObjectNode object) {
        JsonNode refunds = object.get(REFUNDS);
        if (refunds != null && refunds.isObject() && refunds.get(TOTAL_MINOR) != null
                && refunds.get(TOTAL_MINOR).isNumber()) {
            object.remove(REFUNDS);
            object.put(AMOUNT_REFUNDED_MINOR, refunds.get(TOTAL_MINOR).longValue());
        }
    }

    private static void convertTimestamp(ObjectNode object, String name, String timestamp) {
        try {
            object.put(name, Instant.parse(timestamp).getEpochSecond());
        } catch (DateTimeParseException notATimestamp) {
            // leave the value as it is: the field name says timestamp, the value disagrees
        }
    }
}
