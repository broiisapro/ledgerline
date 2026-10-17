package dev.ledgerline.core;

import java.util.Optional;
import java.util.stream.Stream;

/** Actions that move a payment intent (FR-1.10). */
public enum PiAction {
    CONFIRM("confirm"),
    SUCCEED("succeed"),
    FAIL("fail"),
    CANCEL("cancel"),
    REFUND_PARTIAL("refund_partial"),
    REFUND_FULL("refund_full"),
    DISPUTE_OPENED("dispute_opened"),
    DISPUTE_WON("dispute_won"),
    DISPUTE_LOST("dispute_lost");

    private final String wireName;

    PiAction(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<PiAction> fromWire(String wireName) {
        return Stream.of(values()).filter(action -> action.wireName.equals(wireName)).findFirst();
    }
}
