package dev.ledgerline.core;

/** Reasons a {@link LedgerService#post(EntryRequest)} or a reversal can be rejected. */
public enum RejectionCode {
    UNBALANCED,
    CURRENCY_MISMATCH,
    ZERO_AMOUNT,
    INSUFFICIENT_FUNDS,
    ALREADY_REVERSED,
    UNKNOWN_ACCOUNT
}
