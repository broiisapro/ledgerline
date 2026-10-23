package dev.ledgerline.api.seed;

import dev.ledgerline.core.CurrencyCode;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * The deterministic shape of the demo data (FR-1.31): exactly {@code paymentIntents} payments over
 * {@code days} UTC business days, with a realistic mix of successes, declines, timeouts, refunds and
 * two disputes. Everything is drawn from one master seed in a fixed order, so the same seed produces
 * the same amounts, currencies and refund choices on every run.
 *
 * <p>The first day carries exactly one successful payment, because that is the day the seed
 * corrupts: with one file record, a duplicate rate of one, one skew and one phantom produce exactly
 * one break of each kind (decision K39). It is the first day because a later day's file would also
 * contain the previous day's payout records, and the duplicate rate would multiply them too. The
 * two disputes are forced onto the last day, after that day's normal charges: a dispute debits the
 * merchant and credits {@code processor_receivable}, and processing another capture after it would
 * trip the funds guard on the receivable until the K37 fix lands (issue #143). The seed picks a
 * processor seed that makes one dispute win and the other lose, so the demo always shows both
 * outcomes.
 */
final class SeedPlan {

    static final int SPECIAL_DAY = 1;
    private static final double TIMEOUT_SHARE = 0.02;
    private static final double GENERIC_DECLINE_SHARE = 0.08;
    private static final double INSUFFICIENT_FUNDS_SHARE = 0.05;
    private static final double REFUND_SHARE = 0.12;

    private SeedPlan() {
    }

    enum Kind {
        SUCCESS("pm_test_visa"),
        GENERIC_DECLINE("pm_test_decline_generic"),
        INSUFFICIENT_FUNDS_DECLINE("pm_test_decline_insufficient_funds"),
        TIMEOUT("pm_test_timeout"),
        DISPUTE("pm_test_dispute");

        private final String paymentMethod;

        Kind(String paymentMethod) {
            this.paymentMethod = paymentMethod;
        }

        String paymentMethod() {
            return paymentMethod;
        }

        boolean approved() {
            return this == SUCCESS || this == TIMEOUT || this == DISPUTE;
        }
    }

    record PlannedPayment(int day, Kind kind, CurrencyCode currency, long amountMinor,
            boolean refund, boolean fullRefund) {
    }

    static List<PlannedPayment> build(long seed, int total, int days) {
        if (total < 3) {
            throw new IllegalArgumentException("the demo needs at least three payments: " + total);
        }
        if (days < 2) {
            throw new IllegalArgumentException("the demo needs at least two days: " + days);
        }
        int specialDay = Math.min(SPECIAL_DAY, days);
        int disputeDay = disputeDay(days);
        int[] counts = countsPerDay(total, days, specialDay, disputeDay);
        SplittableRandom rng = new SplittableRandom(seed);
        SplittableRandom refunds = new SplittableRandom(seed * 31 + 7);
        List<PlannedPayment> plan = new ArrayList<>(total);
        for (int day = 1; day <= days; day++) {
            for (int index = 0; index < counts[day]; index++) {
                Kind kind;
                if (day == specialDay) {
                    // the single record of the corrupted day must be an approved charge
                    kind = Kind.SUCCESS;
                } else if (day == disputeDay && index < 2) {
                    kind = Kind.DISPUTE;
                } else {
                    kind = drawKind(rng);
                }
                CurrencyCode currency = drawCurrency(rng);
                long amount = 500 + rng.nextInt(49_500);
                // the corrupted day's single record must stay a lone charge
                boolean refundable = kind == Kind.SUCCESS && day != specialDay;
                boolean refund = refundable && refunds.nextDouble() < REFUND_SHARE;
                boolean full = refund && refunds.nextBoolean();
                plan.add(new PlannedPayment(day, kind, currency, amount, refund, full));
            }
        }
        return List.copyOf(plan);
    }

    /**
     * One special day with a single record, and the rest of the payments spread as evenly as the
     * remainder allows. The total is exact, which is what keeps the demo's payment count honest.
     */
    /** The last day, which is never the single-record corrupted day for a multi-day demo. */
    static int disputeDay(int days) {
        return days;
    }

    private static int[] countsPerDay(int total, int days, int specialDay, int disputeDay) {
        int[] counts = new int[days + 1];
        counts[specialDay] = 1;
        int remaining = total - 1;
        int otherDays = days - 1;
        int base = remaining / otherDays;
        int extra = remaining % otherDays;
        for (int day = 1; day <= days; day++) {
            if (day == specialDay) {
                continue;
            }
            counts[day] = base;
        }
        for (int day = 1; day <= days && extra > 0; day++) {
            if (day != specialDay) {
                counts[day]++;
                extra--;
            }
        }
        if (counts[disputeDay] < 2) {
            throw new IllegalArgumentException("day " + disputeDay
                    + " needs two payments for the two disputes: " + counts[disputeDay]);
        }
        return counts;
    }

    private static Kind drawKind(SplittableRandom rng) {
        double draw = rng.nextDouble();
        if (draw < TIMEOUT_SHARE) {
            return Kind.TIMEOUT;
        }
        if (draw < TIMEOUT_SHARE + GENERIC_DECLINE_SHARE) {
            return Kind.GENERIC_DECLINE;
        }
        if (draw < TIMEOUT_SHARE + GENERIC_DECLINE_SHARE + INSUFFICIENT_FUNDS_SHARE) {
            return Kind.INSUFFICIENT_FUNDS_DECLINE;
        }
        return Kind.SUCCESS;
    }

    private static CurrencyCode drawCurrency(SplittableRandom rng) {
        double draw = rng.nextDouble();
        if (draw < 0.70) {
            return CurrencyCode.CAD;
        }
        return draw < 0.90 ? CurrencyCode.USD : CurrencyCode.EUR;
    }
}
