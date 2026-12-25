package dev.ledgerline.api.payments.es;

/** An event that can't follow the ones before it. Nothing was changed. */
public final class IllegalPaymentEventException extends IllegalStateException {

    IllegalPaymentEventException(String message) {
        super(message);
    }
}
