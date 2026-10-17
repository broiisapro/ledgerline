package dev.ledgerline.core;

import java.util.Optional;
import java.util.stream.Stream;

/** Payment intent states (FR-1.10). {@link #wireName()} is the value used by the API and the row. */
public enum PiState {
    REQUIRES_PAYMENT_METHOD("requires_payment_method"),
    PROCESSING("processing"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    CANCELED("canceled"),
    PARTIALLY_REFUNDED("partially_refunded"),
    REFUNDED("refunded"),
    DISPUTED("disputed"),
    DISPUTE_LOST("dispute_lost");

    private final String wireName;

    PiState(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<PiState> fromWire(String wireName) {
        return Stream.of(values()).filter(state -> state.wireName.equals(wireName)).findFirst();
    }

    /** True for the states from which no action moves the intent any further. */
    public boolean terminal() {
        return this == FAILED || this == CANCELED || this == REFUNDED || this == DISPUTE_LOST;
    }
}
