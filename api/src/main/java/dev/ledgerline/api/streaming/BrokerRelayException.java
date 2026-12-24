package dev.ledgerline.api.streaming;

/** The broker did not confirm every message of a batch; the next batch starts with those. */
public class BrokerRelayException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    BrokerRelayException(int unconfirmed, Exception cause) {
        super("the broker did not confirm " + unconfirmed + " message(s)", cause);
    }
}
