package dev.ledgerline.api.auth;

/** Email or password is wrong; answered as {@code 401 invalid_credentials} by {@link AuthExceptionHandler}. */
public class InvalidCredentialsException extends RuntimeException {

    public InvalidCredentialsException() {
        super("Email or password is incorrect.");
    }
}
