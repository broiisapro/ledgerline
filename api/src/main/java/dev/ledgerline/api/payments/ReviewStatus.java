package dev.ledgerline.api.payments;

import java.util.Locale;

/** Where a payment the risk check has held stands. A payment that was never held has none. */
public enum ReviewStatus {
    PENDING,
    APPROVED,
    REJECTED;

    /** The value in the database and in the API. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    static ReviewStatus fromWire(String value) {
        return value == null ? null : valueOf(value.toUpperCase(Locale.ROOT));
    }
}
