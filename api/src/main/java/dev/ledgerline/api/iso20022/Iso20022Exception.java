package dev.ledgerline.api.iso20022;

/** A bank message that can't be written from the given values, or a document that isn't a valid one. */
public class Iso20022Exception extends RuntimeException {

    public Iso20022Exception(String message) {
        super(message);
    }

    public Iso20022Exception(String message, Throwable cause) {
        super(message, cause);
    }
}
