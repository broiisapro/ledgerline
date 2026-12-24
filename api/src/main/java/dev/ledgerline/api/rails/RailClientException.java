package dev.ledgerline.api.rails;

/** The rail could not be asked, or its answer could not be read. The caller retries later. */
public class RailClientException extends RuntimeException {

    private final String errorClass;

    public RailClientException(String errorClass, String message, Throwable cause) {
        super(message, cause);
        this.errorClass = errorClass;
    }

    /** A stable, log-friendly class such as {@code timeout}, {@code connect_error} or {@code http_503}. */
    public String errorClass() {
        return errorClass;
    }
}
