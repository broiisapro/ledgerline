package dev.ledgerline.api.payouts;

import java.util.Optional;

/**
 * The contract's payout statuses. {@code in_transit} is a payout the bank rail has
 * accepted but not resolved yet; the rail's {@code payout.paid|failed} event moves it
 * to its terminal state.
 */
public enum PayoutStatus {

    PENDING("pending"),
    IN_TRANSIT("in_transit"),
    PAID("paid"),
    FAILED("failed");

    private final String wireName;

    PayoutStatus(String wireName) {
        this.wireName = wireName;
    }

    /** The value the contract and the {@code payouts.status} column use. */
    public String wireName() {
        return wireName;
    }

    /** Parses the wire value; empty for anything else. */
    public static Optional<PayoutStatus> fromWire(String value) {
        for (PayoutStatus status : values()) {
            if (status.wireName.equals(value)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}
