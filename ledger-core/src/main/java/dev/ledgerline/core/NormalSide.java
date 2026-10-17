package dev.ledgerline.core;

/**
 * The side on which an account is expected to carry a positive balance.
 *
 * <p>Storage is always signed with debit positive; this is the single place where a signed sum is
 * turned into normal-side presentation (PRD section 5, "Sign convention").
 */
public enum NormalSide {
    DEBIT("debit"),
    CREDIT("credit");

    private final String wireName;

    NormalSide(String wireName) {
        this.wireName = wireName;
    }

    /**
     * Presents a signed storage sum in the account's normal direction: the result is positive when
     * the account holds its normal balance.
     */
    public long present(long signedSum) {
        return this == DEBIT ? signedSum : Math.negateExact(signedSum);
    }

    /** The value the API and the contract use ({@code debit} / {@code credit}). */
    public String wireName() {
        return wireName;
    }
}
