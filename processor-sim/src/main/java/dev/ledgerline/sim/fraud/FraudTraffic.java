package dev.ledgerline.sim.fraud;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.DeterministicRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * Traffic for one merchant in which every payment is labelled with what it really is. It comes in
 * rounds: thirty normal payments over about a day, with one series of each kind of fraud among them.
 * Some normal customers travel or ask for a refund, and some fraud looks normal, so no set of rules
 * gets everything right.
 *
 * <p>Every round is drawn from the seed and its own number, so the same seed always gives the same
 * traffic and a longer run begins with the shorter one.
 */
public final class FraudTraffic {

    private static final int NORMAL_PER_ROUND = 30;
    /** Fraud starts after this many normal payments, when there is something to compare it with. */
    private static final int NORMAL_BEFORE_FRAUD = 20;
    private static final int CARD_TESTING_PAYMENTS = 45;
    private static final int OUTSIZED_PAYMENTS = 3;
    private static final int MISMATCH_PAYMENTS = 4;
    private static final int REFUND_ABUSE_PAYMENTS = 8;

    private static final double TRAVELLER_SHARE = 0.04;
    private static final double NORMAL_REFUND_SHARE = 0.05;

    private static final String CARD = "pm_test_visa";
    private static final String HOME = "CA";
    private static final List<String> ABROAD = List.of("US", "GB", "FR", "JP");

    private final SplittableRandom random;
    private final List<SimulatedPayment> payments;

    private FraudTraffic(SplittableRandom random, List<SimulatedPayment> payments) {
        this.random = random;
        this.payments = payments;
    }

    /** The payments of {@code rounds} rounds, in the order they are made. */
    public static List<SimulatedPayment> generate(long seed, int rounds) {
        if (rounds < 1) {
            throw new IllegalArgumentException("the traffic needs at least one round: " + rounds);
        }
        List<SimulatedPayment> payments = new ArrayList<>();
        for (int round = 1; round <= rounds; round++) {
            new FraudTraffic(DeterministicRandom.stream(seed, "round-" + round, "fraud-traffic"), payments).round();
        }
        return List.copyOf(payments);
    }

    private void round() {
        Map<Integer, List<Runnable>> fraudAfter = new TreeMap<>();
        List<Runnable> series = new ArrayList<>(List.of(this::cardTesting, this::outsizedAmounts,
                this::countryMismatches, this::refundAbuse));
        Collections.shuffle(series, Random.from(random));
        for (Runnable one : series) {
            fraudAfter.computeIfAbsent(random.nextInt(NORMAL_BEFORE_FRAUD, NORMAL_PER_ROUND + 1),
                    position -> new ArrayList<>()).add(one);
        }
        for (int made = 1; made <= NORMAL_PER_ROUND; made++) {
            normal();
            fraudAfter.getOrDefault(made, List.of()).forEach(Runnable::run);
        }
    }

    private void normal() {
        String cardCountry = random.nextDouble() < TRAVELLER_SHARE ? abroad() : HOME;
        add(FraudLabel.NORMAL, minutes(15, 80), usualAmount(), cardCountry, random.nextDouble() < NORMAL_REFUND_SHARE);
    }

    private void cardTesting() {
        Duration after = minutes(5, 30);
        for (int i = 0; i < CARD_TESTING_PAYMENTS; i++) {
            add(FraudLabel.CARD_TESTING, after, random.nextLong(100, 301), HOME, false);
            after = Duration.ZERO;
        }
    }

    private void outsizedAmounts() {
        for (int i = 0; i < OUTSIZED_PAYMENTS; i++) {
            add(FraudLabel.OUTSIZED_AMOUNT, minutes(5, 20), random.nextLong(120_000, 400_001), HOME, false);
        }
    }

    private void countryMismatches() {
        for (int i = 0; i < MISMATCH_PAYMENTS; i++) {
            add(FraudLabel.COUNTRY_MISMATCH, minutes(5, 20), usualAmount(), abroad(), false);
        }
    }

    private void refundAbuse() {
        for (int i = 0; i < REFUND_ABUSE_PAYMENTS; i++) {
            add(FraudLabel.REFUND_ABUSE, minutes(2, 10), usualAmount(), HOME, true);
        }
    }

    private void add(FraudLabel label, Duration after, long amountMinor, String cardCountry, boolean refunded) {
        payments.add(new SimulatedPayment(label, after, amountMinor, CurrencyCode.CAD, CARD, cardCountry, HOME,
                refunded));
    }

    /** Mostly 20 to 80 dollars, never more than 200. */
    private long usualAmount() {
        long amount = Math.round(4_000 * Math.exp(0.5 * random.nextGaussian()));
        return Math.clamp(amount, 500, 20_000);
    }

    private Duration minutes(int least, int most) {
        return Duration.ofMinutes(random.nextInt(least, most + 1));
    }

    private String abroad() {
        return ABROAD.get(random.nextInt(ABROAD.size()));
    }
}
