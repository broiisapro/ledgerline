package dev.ledgerline.api.processor.events;

import dev.ledgerline.api.processor.ProcessorClient;
import java.util.Set;

/**
 * Applies one kind of processor feed event (decision K29). The {@link ProcessorEventConsumer} owns
 * the transaction and the cursor; a listener's work commits with the cursor advance, so an event is
 * never applied without being marked consumed and never marked consumed without being applied.
 *
 * <p>{@link #apply} runs inside the consumer's transaction (Spring {@code MANDATORY}): a listener
 * must be idempotent per event id, because a crash between the effect and the commit re-delivers the
 * page.
 */
public interface ProcessorEventListener {

    /** The event types (for example {@code payout.paid}) this listener applies. */
    Set<String> eventTypes();

    /** Applies one event inside the consumer's transaction. */
    void apply(ProcessorClient.ProcessorEvent event);
}
