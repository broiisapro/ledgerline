package dev.ledgerline.api.idempotency;

/**
 * An {@code Idempotency-Key} header value that is neither an RFC 8941 {@code sf-string} nor a bare
 * token, or that violates the 1–255 character bound of FR-1.18. The filter answers it with
 * {@code 400}; the raw value is never echoed back.
 */
public class InvalidIdempotencyKeyException extends RuntimeException {

    public InvalidIdempotencyKeyException(String reason) {
        super(reason);
    }
}
