package dev.ledgerline.api.rails;

/** What can happen to a money request. */
public enum MoneyRequestAction {
    /** The payer agreed to pay. */
    ACCEPT,
    /** The payer, or the rail itself, refused. */
    DECLINE,
    /** Nobody answered in time. */
    EXPIRE,
    /** The merchant withdrew it. */
    CANCEL
}
