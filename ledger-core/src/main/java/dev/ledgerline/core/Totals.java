package dev.ledgerline.core;

/**
 * Debit, credit and net totals for one currency and layer in a trial balance (FR-1.8).
 *
 * <p>Amounts are debit-positive: {@code debits} sums the positive postings, {@code credits} the
 * absolute value of the negative ones, and {@code net = debits - credits} is the signed sum, which
 * is zero for every currency and layer because every entry balances.
 */
public record Totals(long debits, long credits, long net) {

    public static final Totals ZERO = new Totals(0, 0, 0);

    public static Totals of(long debits, long credits) {
        return new Totals(debits, credits, Math.subtractExact(debits, credits));
    }

    public boolean isZero() {
        return debits == 0 && credits == 0 && net == 0;
    }
}
