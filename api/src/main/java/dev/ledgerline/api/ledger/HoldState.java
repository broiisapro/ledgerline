package dev.ledgerline.api.ledger;

/** The lifecycle of a hold (FR-1.5); the wire values are the lowercase contract enum. */
public enum HoldState {
    ACTIVE("active"),
    RELEASED("released"),
    CAPTURED("captured"),
    EXPIRED("expired");

    private final String wireName;

    HoldState(String wireName) {
        this.wireName = wireName;
    }

    /** The value the API and the contract use. */
    public String wireName() {
        return wireName;
    }

    public static HoldState fromWire(String wireName) {
        for (HoldState state : values()) {
            if (state.wireName.equals(wireName)) {
                return state;
            }
        }
        throw new IllegalArgumentException("unknown hold state: " + wireName);
    }
}
