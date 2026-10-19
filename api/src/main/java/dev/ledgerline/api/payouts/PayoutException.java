package dev.ledgerline.api.payouts;

import org.springframework.http.HttpStatus;

/**
 * A payout the API refuses to create (FR-1.16): an amount over the available balance, nothing
 * available at all, or a second payout for the same merchant, currency and UTC day. The contract
 * documents only {@code 422} codes on {@code POST /v1/payouts}, so both map to
 * {@code 422 insufficient_funds} and {@code 422 invalid_request}.
 */
public class PayoutException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    private PayoutException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    /** {@code 422 insufficient_funds}: there is nothing (or not enough) available to pay out. */
    public static PayoutException insufficientFunds(String detail) {
        return new PayoutException(HttpStatus.UNPROCESSABLE_CONTENT, "insufficient_funds", detail);
    }

    /** {@code 422 invalid_request}: the request cannot be honoured (a payout already exists, no account). */
    public static PayoutException invalidRequest(String detail) {
        return new PayoutException(HttpStatus.UNPROCESSABLE_CONTENT, "invalid_request", detail);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
