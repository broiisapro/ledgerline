package dev.ledgerline.api.seed;

/**
 * A seed step answered with a status the seed cannot continue from. The message carries the HTTP
 * status and the problem's {@code code} and {@code detail}, so a failed {@code docker compose up}
 * says which call broke instead of only that the seed exited non-zero.
 */
public class SeedException extends RuntimeException {

    private final int status;

    public SeedException(int status, String message) {
        super(message);
        this.status = status;
    }

    public SeedException(String message) {
        this(0, message);
    }

    public SeedException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
    }

    public int status() {
        return status;
    }
}
