package dev.ledgerline.api.outbox;

import dev.ledgerline.api.common.MerchantId;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One domain event, in the shape the outbox stores and the webhook envelope renders:
 * {@code {id, type, api_version, created, data: {object}}}. The canonical object is never rendered
 * directly to a client: the versioning layer transforms it first (FR-1.21).
 *
 * @param type the event type, for example {@code payment_intent.succeeded}
 * @param aggregateType the kind of aggregate the event belongs to
 * @param aggregateId the aggregate's id, for example {@code pi_…}
 * @param merchant the merchant the event belongs to
 * @param canonicalObject the newest-version representation of the object
 * @param occurredAt business time of the change, from the injected clock
 */
public record DomainEvent(String type, String aggregateType, String aggregateId, MerchantId merchant,
                          Map<String, Object> canonicalObject, Instant occurredAt) {

    public DomainEvent {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(aggregateType, "aggregateType");
        Objects.requireNonNull(aggregateId, "aggregateId");
        Objects.requireNonNull(merchant, "merchant");
        canonicalObject = Map.copyOf(Objects.requireNonNull(canonicalObject, "canonicalObject"));
        Objects.requireNonNull(occurredAt, "occurredAt");
    }
}
