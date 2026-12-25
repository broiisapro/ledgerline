package dev.ledgerline.api.payments.es;

import java.time.Instant;
import java.util.Objects;

/** An event in its place: the payment it belongs to, its number there (from 1), and when it happened. */
public record SequencedEvent(String intentId, long seq, Instant occurredAt, PaymentIntentEvent event) {

    public SequencedEvent {
        Objects.requireNonNull(intentId, "intentId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(event, "event");
    }
}
