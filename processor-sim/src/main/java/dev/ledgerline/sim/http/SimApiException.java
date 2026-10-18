package dev.ledgerline.sim.http;

import org.springframework.http.HttpStatus;

/** A caller error with the HTTP status and machine-readable code the sim answers with. */
class SimApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    SimApiException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }
}
