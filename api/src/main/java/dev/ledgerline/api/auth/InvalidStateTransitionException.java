package dev.ledgerline.api.auth;

/**
 * An action is not allowed from the object's current state (for example rolling a revoked API key);
 * answered as {@code 409 invalid_state_transition} by {@link AuthExceptionHandler}.
 */
public class InvalidStateTransitionException extends RuntimeException {

    public InvalidStateTransitionException(String message) {
        super(message);
    }
}
