package dev.ledgerline.api.seed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The demo plan's promises: exactly the requested number of payments, a deterministic mix, two
 * disputes on day one, and one approved payment on the corrupted day so the three-break shape is
 * exact.
 */
class SeedPlanTest {

    private static final long SEED = 20261017L;

    @Test
    void thePlanHasExactlyTheRequestedPayments() {
        List<SeedPlan.PlannedPayment> plan = SeedPlan.build(SEED, 500, 30);

        assertEquals(500, plan.size());
    }

    @Test
    void theSpecialDayHasOneApprovedPaymentAndNoRefund() {
        List<SeedPlan.PlannedPayment> plan = SeedPlan.build(SEED, 500, 30);

        List<SeedPlan.PlannedPayment> special = plan.stream()
                .filter(payment -> payment.day() == SeedPlan.SPECIAL_DAY).toList();
        assertEquals(1, special.size());
        assertEquals(SeedPlan.Kind.SUCCESS, special.getFirst().kind());
        assertTrue(!special.getFirst().refund());
    }

    @Test
    void theDisputeDayHasTheTwoDisputesAndEnoughOtherPayments() {
        int disputeDay = SeedPlan.disputeDay(30);
        List<SeedPlan.PlannedPayment> disputes = SeedPlan.build(SEED, 500, 30).stream()
                .filter(payment -> payment.day() == disputeDay).toList();

        List<SeedPlan.Kind> kinds = disputes.stream().map(SeedPlan.PlannedPayment::kind).toList();
        assertEquals(2, kinds.stream().filter(kind -> kind == SeedPlan.Kind.DISPUTE).count());
        assertTrue(disputes.size() >= 2);
        assertTrue(kinds.subList(0, 2).stream().allMatch(kind -> kind == SeedPlan.Kind.DISPUTE));
        assertEquals(30, disputeDay, "the disputes stay on the last day, after every capture");
    }

    @Test
    void theMixContainsSuccessesDeclinesTimeoutsAndBothRefundSizes() {
        List<SeedPlan.PlannedPayment> plan = SeedPlan.build(SEED, 500, 30);
        Set<SeedPlan.Kind> kinds = plan.stream().map(SeedPlan.PlannedPayment::kind)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(SeedPlan.Kind.class)));
        Set<String> currencies = plan.stream().map(payment -> payment.currency().name())
                .collect(Collectors.toSet());

        assertEquals(EnumSet.allOf(SeedPlan.Kind.class), kinds);
        assertTrue(currencies.containsAll(Set.of("CAD", "USD", "EUR")), currencies.toString());
        assertTrue(plan.stream().anyMatch(payment -> payment.refund() && payment.fullRefund()),
                "some refunds are full");
        assertTrue(plan.stream().anyMatch(payment -> payment.refund() && !payment.fullRefund()),
                "some refunds are partial");
        assertTrue(plan.stream().noneMatch(payment -> payment.refund() && !payment.kind().approved()),
                "only approved payments are refunded");
    }

    @Test
    void theSameSeedProducesTheSamePlan() {
        assertEquals(SeedPlan.build(SEED, 500, 30), SeedPlan.build(SEED, 500, 30));
        assertTrue(!SeedPlan.build(SEED + 1, 500, 30).equals(SeedPlan.build(SEED, 500, 30)));
    }

    @Test
    void aShortRunStillHasASingleRecordSpecialDay() {
        List<SeedPlan.PlannedPayment> plan = SeedPlan.build(SEED, 20, 5);

        assertEquals(20, plan.size());
        assertEquals(1, plan.stream().filter(payment -> payment.day() == SeedPlan.SPECIAL_DAY).count());
    }
}
