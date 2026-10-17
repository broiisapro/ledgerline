package dev.ledgerline.api.versioning;

/** Thrown when a request names an API version the service does not publish; answered with 400. */
public class UnknownApiVersionException extends RuntimeException {

    private final String requested;

    public UnknownApiVersionException(String requested) {
        super("unknown API version: " + requested + "; published versions are "
                + ApiVersion.published().map(ApiVersion::value).toList());
        this.requested = requested;
    }

    public String requested() {
        return requested;
    }
}
