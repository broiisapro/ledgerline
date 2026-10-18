package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.RejectionCode;
import org.springframework.http.HttpStatus;

/**
 * The one place a {@link PostResult.Rejected} becomes HTTP (FR-1.2, FR-1.6, FR-1.3): the entry
 * rules and the funds guard are {@code 422}, an already-reversed entry is {@code 409}, and an
 * account the merchant cannot see is {@code 404} rather than {@code 403} (FR-1.22).
 */
final class LedgerRejections {

    private LedgerRejections() {
    }

    /** Throws the mapped problem for a rejected result; a posted result returns untouched. */
    static void raiseIfRejected(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw rejection(rejected.code(), rejected.detail());
        }
    }

    /**
     * The HTTP meaning of one rejection code. {@code UNKNOWN_ACCOUNT} throws the auth module's
     * {@link NotFoundException} so every 404 in the application has one mapping.
     */
    static LedgerRejectionException rejection(RejectionCode code, String detail) {
        if (code == RejectionCode.UNKNOWN_ACCOUNT) {
            throw new NotFoundException(detail);
        }
        return switch (code) {
            case UNBALANCED -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT, "unbalanced_entry",
                    detail);
            case CURRENCY_MISMATCH -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "currency_mismatch", detail);
            case ZERO_AMOUNT -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT, "zero_amount",
                    detail);
            case INSUFFICIENT_FUNDS -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "insufficient_funds", detail);
            case ALREADY_REVERSED -> new LedgerRejectionException(HttpStatus.CONFLICT, "already_reversed", detail);
            case UNKNOWN_ACCOUNT -> throw new IllegalStateException("handled above");
        };
    }
}
