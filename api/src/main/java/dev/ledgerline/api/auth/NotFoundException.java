package dev.ledgerline.api.auth;

/**
 * No such object for the requesting merchant. Mapped to {@code 404 not_found} by
 * {@link AuthExceptionHandler}.
 *
 * <p>Cross-merchant access raises this rather than a 403 on purpose (FR-1.22): a 403 would confirm
 * that the other merchant's object exists.
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
