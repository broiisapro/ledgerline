package dev.ledgerline.api.streaming;

/** Publishes the committed rows of one table to the broker, a batch at a time. */
interface BatchRelay {

    /** A short name for threads and logs. */
    String name();

    /**
     * Sends at most one batch.
     *
     * @return how many messages were confirmed; 0 also when another instance is relaying
     * @throws BrokerRelayException when the broker did not confirm everything. What it did confirm is
     *         recorded, and the next call starts with what is not.
     */
    int relayBatch();
}
