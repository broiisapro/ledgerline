package dev.ledgerline.api.payouts;

import java.util.Optional;

/** The contract's payout schedule modes: a daily UTC run, or manual payouts only. */
public enum PayoutScheduleMode {

    DAILY("daily"),
    MANUAL("manual");

    private final String wireName;

    PayoutScheduleMode(String wireName) {
        this.wireName = wireName;
    }

    /** The value the contract uses ({@code daily} / {@code manual}). */
    public String wireName() {
        return wireName;
    }

    /** Parses the wire value; empty for anything else. */
    public static Optional<PayoutScheduleMode> fromWire(String value) {
        for (PayoutScheduleMode mode : values()) {
            if (mode.wireName.equals(value)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
