package dev.ledgerline.api.rails;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** Where a money request stands. Every status but {@link #REQUESTED} is final. */
public enum MoneyRequestStatus {
    REQUESTED,
    ACCEPTED,
    DECLINED,
    EXPIRED,
    CANCELLED;

    /** The spelling in the API and in the database. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<MoneyRequestStatus> fromWire(String value) {
        return Arrays.stream(values()).filter(status -> status.wireName().equals(value)).findFirst();
    }

    public boolean terminal() {
        return this != REQUESTED;
    }
}
