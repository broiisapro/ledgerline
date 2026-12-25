package dev.ledgerline.api.payments.es;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import java.util.stream.Collectors;
import org.jooq.JSONB;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code type} and {@code payload} columns of {@code payment_intent_events}. Names and values
 * are written like the columns of {@code payment_intents}, so the import migration can write the
 * same payloads in SQL.
 *
 * <p>Reading is strict. A payload with an unknown or a missing field would give a wrong state
 * without anyone noticing, so it is an error.
 */
public final class PaymentEventJson {

    private static final Map<Class<? extends PaymentIntentEvent>, String> TYPES = Map.ofEntries(
            Map.entry(PaymentIntentEvent.Created.class, "created"),
            Map.entry(PaymentIntentEvent.Confirmed.class, "confirmed"),
            Map.entry(PaymentIntentEvent.Canceled.class, "canceled"),
            Map.entry(PaymentIntentEvent.HeldForReview.class, "held_for_review"),
            Map.entry(PaymentIntentEvent.ReviewApproved.class, "review_approved"),
            Map.entry(PaymentIntentEvent.ReviewRejected.class, "review_rejected"),
            Map.entry(PaymentIntentEvent.Blocked.class, "blocked"),
            Map.entry(PaymentIntentEvent.ChargeApproved.class, "charge_approved"),
            Map.entry(PaymentIntentEvent.ChargeDeclined.class, "charge_declined"),
            Map.entry(PaymentIntentEvent.ChargeUnknown.class, "charge_unknown"),
            Map.entry(PaymentIntentEvent.RefundReserved.class, "refund_reserved"),
            Map.entry(PaymentIntentEvent.RefundSucceeded.class, "refund_succeeded"),
            Map.entry(PaymentIntentEvent.RefundReleased.class, "refund_released"),
            Map.entry(PaymentIntentEvent.DisputeOpened.class, "dispute_opened"),
            Map.entry(PaymentIntentEvent.DisputeWon.class, "dispute_won"),
            Map.entry(PaymentIntentEvent.DisputeLost.class, "dispute_lost"),
            Map.entry(PaymentIntentEvent.Settled.class, "settled"),
            Map.entry(PaymentIntentEvent.Imported.class, "imported"));

    private static final Map<String, Class<? extends PaymentIntentEvent>> CLASSES = TYPES.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getValue, Map.Entry::getKey));

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .changeDefaultPropertyInclusion(inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL))
            .enable(EnumFeature.WRITE_ENUMS_TO_LOWERCASE)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private PaymentEventJson() {
    }

    /** The value of the {@code type} column. */
    public static String type(PaymentIntentEvent event) {
        return TYPES.get(event.getClass());
    }

    /** The value of the {@code payload} column. */
    public static JSONB payload(PaymentIntentEvent event) {
        return JSONB.valueOf(MAPPER.writeValueAsString(event));
    }

    /** The event of a stored row. */
    public static PaymentIntentEvent read(String type, JSONB payload) {
        Class<? extends PaymentIntentEvent> event = CLASSES.get(type);
        if (event == null) {
            throw new IllegalStateException("unknown payment event type: " + type);
        }
        try {
            return MAPPER.readValue(payload.data(), event);
        } catch (JacksonException failure) {
            throw new IllegalStateException("stored " + type + " event is not readable: " + payload.data(), failure);
        }
    }
}
