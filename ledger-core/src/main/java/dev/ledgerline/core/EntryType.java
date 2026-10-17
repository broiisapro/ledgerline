package dev.ledgerline.core;

/**
 * Journal entry types (PRD section 9).
 *
 * <p>{@link #forced()} types may overdraw an account past its overdraft limit (FR-1.6); the
 * overdraft is flagged on the response and in the timeline.
 */
public enum EntryType {
    TRANSFER,
    PAYMENT_CAPTURE,
    SETTLEMENT,
    REFUND,
    DISPUTE_DEBIT,
    DISPUTE_REVERSAL,
    PAYOUT,
    HOLD,
    HOLD_RELEASE,
    FX_CONVERSION,
    REVERSAL,
    PROCESSOR_ADJUSTMENT,
    OPENING;

    /** True for the entry types that are allowed to overdraw a merchant balance (FR-1.6). */
    public boolean forced() {
        return this == DISPUTE_DEBIT || this == PROCESSOR_ADJUSTMENT;
    }
}
