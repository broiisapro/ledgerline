package dev.ledgerline.api.ledger;

import dev.ledgerline.core.RejectionCode;
import java.util.Objects;

/**
 * An FX operation that cannot proceed: the quote does not exist for this merchant, it expired, it
 * was already used, or the journal rejected the conversion entry (for example
 * {@code INSUFFICIENT_FUNDS} when the source balance cannot cover the amount).
 */
public class FxException extends RuntimeException {

    public enum Kind {
        NOT_FOUND,
        EXPIRED,
        USED,
        ENTRY_REJECTED
    }

    private final Kind kind;
    private final RejectionCode rejectionCode;

    private FxException(Kind kind, RejectionCode rejectionCode, String message) {
        super(message);
        this.kind = kind;
        this.rejectionCode = rejectionCode;
    }

    public static FxException notFound(String message) {
        return new FxException(Kind.NOT_FOUND, null, message);
    }

    public static FxException expired(FxQuoteId id) {
        return new FxException(Kind.EXPIRED, null, "FX quote " + id + " expired; request a new quote.");
    }

    public static FxException used(FxQuoteId id) {
        return new FxException(Kind.USED, null, "FX quote " + id + " was already converted.");
    }

    public static FxException rejected(RejectionCode code, String detail) {
        return new FxException(Kind.ENTRY_REJECTED, Objects.requireNonNull(code, "code"), detail);
    }

    public Kind kind() {
        return kind;
    }

    public RejectionCode rejectionCode() {
        return rejectionCode;
    }
}
