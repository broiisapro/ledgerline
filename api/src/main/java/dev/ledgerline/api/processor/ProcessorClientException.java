package dev.ledgerline.api.processor;

/**
 * A processor call that could not be completed or understood: a transport failure on lookup, the
 * event feed or the settlement file (the port has no {@code Unknown} variant for those), or a
 * response the adapter cannot parse.
 *
 * <p>Charge, refund and payout calls never throw this for a timeout, connection error or 5xx: those
 * are {@code Unknown} outcomes that the caller resolves by lookup (FR-1.14).
 */
public class ProcessorClientException extends RuntimeException {

    private final String errorClass;

    public ProcessorClientException(String errorClass, String message) {
        this(errorClass, message, null);
    }

    public ProcessorClientException(String errorClass, String message, Throwable cause) {
        super(message, cause);
        this.errorClass = errorClass;
    }

    /** A stable, log-friendly class such as {@code timeout}, {@code connect_error} or {@code http_503}. */
    public String errorClass() {
        return errorClass;
    }
}
