package dev.ledgerline.core;

/** Thrown when two {@link Money} values of different currencies are combined. */
public class CurrencyMismatchException extends RuntimeException {

    public CurrencyMismatchException(CurrencyCode expected, CurrencyCode actual) {
        super("currency mismatch: expected " + expected + " but got " + actual);
    }

    public CurrencyMismatchException(String message) {
        super(message);
    }
}
