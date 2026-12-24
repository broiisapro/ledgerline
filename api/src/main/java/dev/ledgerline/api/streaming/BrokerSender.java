package dev.ledgerline.api.streaming;

import java.util.List;
import java.util.Optional;

/** Sends messages to the broker and reports which of them it confirmed. */
interface BrokerSender {

    /**
     * Sends the messages and waits until each one is confirmed or has failed. It never throws for a
     * message that failed: the ones that were confirmed have to be recorded all the same.
     */
    Outcome send(List<Message> messages);

    /**
     * @param id the event the message carries
     * @param key messages with the same key stay in order
     * @param body the exact bytes to send
     */
    record Message(String id, String topic, String key, byte[] body) {
    }

    /** The place the broker gave a message. */
    record Confirmed(Message message, int partition, long offset) {
    }

    /**
     * @param confirmed the messages the broker has stored
     * @param failure why the others are not confirmed; they may or may not have been stored
     */
    record Outcome(List<Confirmed> confirmed, Optional<Exception> failure) {
    }
}
