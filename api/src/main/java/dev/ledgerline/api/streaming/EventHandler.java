package dev.ledgerline.api.streaming;

import java.util.Set;

/** What one consumer does with the events of its topics. */
public interface EventHandler {

    /** The consumer's name in the database. Another name starts again at the first message. */
    String consumer();

    Set<String> topics();

    /**
     * Applies one event inside the consumer's transaction, so it may only write to the database. It
     * is called once per event id. When it throws, the whole batch is rolled back and tried again.
     */
    void apply(ConsumedEvent event);
}
