package dev.ledgerline.api.streaming;

/** The broker did not confirm every event of a batch; the next batch starts with those. */
public class BrokerRelayException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    BrokerRelayException(int unconfirmed, Exception cause) {
        super("the broker did not confirm " + unconfirmed + " event(s)", cause);
    }
}
