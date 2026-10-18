package dev.ledgerline.api.ledger;

import dev.ledgerline.core.RejectionCode;
import java.util.Objects;

/**
 * A hold operation that cannot proceed: the hold does not exist for this merchant, it is not
 * active any more, the capture amount exceeds what is held, or the journal rejected the entry
 * (for example {@code INSUFFICIENT_FUNDS} for a hold that would overdraw the account). The web
 * layer maps each kind to its problem+json response.
 */
public class HoldException extends RuntimeException {

    public enum Kind {
        NOT_FOUND,
        NOT_ACTIVE,
        AMOUNT_EXCEEDS_HELD,
        ENTRY_REJECTED
    }

    private final Kind kind;
    private final RejectionCode rejectionCode;

    private HoldException(Kind kind, RejectionCode rejectionCode, String message) {
        super(message);
        this.kind = kind;
        this.rejectionCode = rejectionCode;
    }

    public static HoldException notFound(String message) {
        return new HoldException(Kind.NOT_FOUND, null, message);
    }

    public static HoldException notActive(HoldId id, HoldState state) {
        return new HoldException(Kind.NOT_ACTIVE, null, "Hold " + id + " is " + state.wireName()
                + "; only an active hold can be released or captured.");
    }

    public static HoldException amountExceedsHeld(long requestedMinor, long heldMinor) {
        return new HoldException(Kind.AMOUNT_EXCEEDS_HELD, null, "Capture of " + requestedMinor
                + " exceeds the held amount of " + heldMinor + ".");
    }

    public static HoldException rejected(RejectionCode code, String detail) {
        return new HoldException(Kind.ENTRY_REJECTED, Objects.requireNonNull(code, "code"), detail);
    }

    public Kind kind() {
        return kind;
    }

    /** The journal's rejection, present only for {@link Kind#ENTRY_REJECTED}. */
    public RejectionCode rejectionCode() {
        return rejectionCode;
    }
}
