package dev.ledgerline.sim.fraud;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** The labelled traffic: repeatable from its seed, and every label looks like what it says. */
class FraudTrafficTest {

    private static final List<SimulatedPayment> TRAFFIC = FraudTraffic.generate(7, 20);

    @Test
    void theSameSeedGivesTheSameTraffic() {
        assertThat(FraudTraffic.generate(7, 20)).isEqualTo(TRAFFIC);
        assertThat(FraudTraffic.generate(8, 20)).isNotEqualTo(TRAFFIC);
    }

    @Test
    void moreRoundsContinueTheSameTraffic() {
        List<SimulatedPayment> shorter = FraudTraffic.generate(7, 3);

        assertThat(TRAFFIC.subList(0, shorter.size())).isEqualTo(shorter);
    }

    @Test
    void oneRoundHasEveryLabelAfterEnoughNormalPaymentsToCompareWith() {
        List<SimulatedPayment> round = FraudTraffic.generate(7, 1);

        assertThat(round).extracting(SimulatedPayment::label).contains(FraudLabel.values());
        assertThat(round.subList(0, 20)).allMatch(payment -> !payment.label().isFraud());
    }

    @Test
    void cardTestingIsABurstOfSmallPaymentsWithOneCard() {
        List<SimulatedPayment> round = FraudTraffic.generate(7, 1);
        List<SimulatedPayment> burst = with(round, FraudLabel.CARD_TESTING);
        int start = round.indexOf(burst.getFirst());

        assertThat(burst).hasSizeGreaterThan(30).allMatch(payment -> payment.amountMinor() <= 300);
        assertThat(burst).extracting(SimulatedPayment::paymentMethod).containsOnly("pm_test_visa");
        assertThat(round.subList(start, start + burst.size())).isEqualTo(burst);
        assertThat(burst.subList(1, burst.size())).allMatch(payment -> payment.after().isZero());
    }

    @Test
    void everythingButABurstLeavesTimeBetweenPayments() {
        assertThat(TRAFFIC).filteredOn(payment -> payment.label() != FraudLabel.CARD_TESTING)
                .allMatch(payment -> payment.after().compareTo(Duration.ofMinutes(2)) >= 0);
    }

    @Test
    void outsizedPaymentsAreFarAboveNormalOnes() {
        long largestNormal = with(TRAFFIC, FraudLabel.NORMAL).stream()
                .mapToLong(SimulatedPayment::amountMinor).max().orElseThrow();

        assertThat(with(TRAFFIC, FraudLabel.OUTSIZED_AMOUNT))
                .isNotEmpty()
                .allMatch(payment -> payment.amountMinor() > 5 * largestNormal);
    }

    @Test
    void aMismatchIsNotAlwaysFraud() {
        Predicate<SimulatedPayment> abroad = payment -> !payment.cardCountry().equals(payment.ipCountry());

        assertThat(with(TRAFFIC, FraudLabel.COUNTRY_MISMATCH)).isNotEmpty().allMatch(abroad);
        assertThat(with(TRAFFIC, FraudLabel.NORMAL)).as("customers who travel").anyMatch(abroad);
        assertThat(with(TRAFFIC, FraudLabel.NORMAL).stream().filter(abroad).count())
                .isLessThan(with(TRAFFIC, FraudLabel.NORMAL).size() / 10);
    }

    @Test
    void refundAbuseIsAlwaysRefundedAndNormalPaymentsRarely() {
        assertThat(with(TRAFFIC, FraudLabel.REFUND_ABUSE)).isNotEmpty().allMatch(SimulatedPayment::refunded);
        assertThat(with(TRAFFIC, FraudLabel.NORMAL).stream().filter(SimulatedPayment::refunded).count())
                .isPositive()
                .isLessThan(with(TRAFFIC, FraudLabel.NORMAL).size() / 10);
    }

    @Test
    void thereIsNoTrafficWithoutARound() {
        assertThatIllegalArgumentException().isThrownBy(() -> FraudTraffic.generate(7, 0));
    }

    private static List<SimulatedPayment> with(List<SimulatedPayment> traffic, FraudLabel label) {
        return traffic.stream().filter(payment -> payment.label() == label).toList();
    }
}
