package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The edge of the velocity window. Counting an attempt that is exactly one window old is the usual
 * mistake: a card used once a minute would then be seen twice in every one-minute window.
 */
class VelocityWindowBoundaryTest {

    private static final Instant NOW = RiskFixtures.NOW;
    private static final Duration WINDOW = Duration.ofSeconds(60);
    /** One attempt per window: the payment being judged is fine, one more in the window is not. */
    private static final RiskRules.Velocity ONE_PER_WINDOW = new RiskRules.Velocity(100, WINDOW, 1);
    /** The resolution of a PostgreSQL timestamp, so the closest two attempts can be. */
    private static final Duration TICK = Duration.ofNanos(1_000);

    @Test
    void anAttemptExactlyOneWindowOldNoLongerCounts() {
        assertAttempts(1, false, NOW.minus(WINDOW));
    }

    @Test
    void anAttemptJustInsideTheWindowCounts() {
        assertAttempts(2, true, NOW.minus(WINDOW).plus(TICK));
    }

    @Test
    void anAttemptJustOutsideTheWindowDoesNotCount() {
        assertAttempts(1, false, NOW.minus(WINDOW).minus(TICK));
    }

    @Test
    void anAttemptAtTheSameInstantCountsAndALaterOneDoesNot() {
        assertAttempts(2, true, NOW);
        assertAttempts(1, false, NOW.plus(TICK));
    }

    @Test
    void aCardUsedOncePerWindowNeverFires() {
        assertAttempts(1, false, NOW.minus(WINDOW), NOW.minus(WINDOW.multipliedBy(2)),
                NOW.minus(WINDOW.multipliedBy(3)));
    }

    private static void assertAttempts(long expected, boolean fired, Instant... prior) {
        RiskAssessment.Finding finding =
                RiskEvaluator.velocity(ONE_PER_WINDOW, RiskFixtures.withAttempts(List.of(prior)));

        assertEquals(expected, finding.inputs().get("attempts"));
        assertEquals(fired, finding.fired());
    }
}
