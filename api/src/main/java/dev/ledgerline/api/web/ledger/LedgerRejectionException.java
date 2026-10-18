package dev.ledgerline.api.web.ledger;

import org.springframework.http.HttpStatus;

/**
 * A ledger rejection with the HTTP meaning the contract gives it: {@code 422} for the entry rules
 * and the funds guard, {@code 409} for an already-reversed entry. Thrown by the controllers'
 * shared {@link LedgerRejections} helper and answered as problem+json by
 * {@link LedgerExceptionHandler}.
 */
public class LedgerRejectionException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    LedgerRejectionException(HttpStatus status, String code, String detail) {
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
