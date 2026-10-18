package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.core.PostResult;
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
        if (!(result instanceof PostResult.Rejected rejected)) {
            return;
        }
        throw switch (rejected.code()) {
            case UNBALANCED -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT, "unbalanced_entry",
                    rejected.detail());
            case CURRENCY_MISMATCH -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "currency_mismatch", rejected.detail());
            case ZERO_AMOUNT -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT, "zero_amount",
                    rejected.detail());
            case INSUFFICIENT_FUNDS -> new LedgerRejectionException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "insufficient_funds", rejected.detail());
            case ALREADY_REVERSED -> new LedgerRejectionException(HttpStatus.CONFLICT, "already_reversed",
                    rejected.detail());
            case UNKNOWN_ACCOUNT -> new NotFoundException(rejected.detail());
        };
    }
}
