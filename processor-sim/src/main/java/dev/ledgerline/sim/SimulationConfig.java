package dev.ledgerline.sim;

import java.time.Duration;
import java.util.Objects;

/**
 * Everything the engine needs besides the clock and the test-card allowlist: the starting fault
 * settings, the rail's flat fees and the simulated delays of the slower rail operations.
 *
 * <p>Fees are flat minor-unit amounts per operation, never percentages (decision A3: money is
 * integer minor units); the demo seed can override any of them. Delays are durations on the
 * injected {@link java.time.Clock}: the engine records when an event becomes due and the callers
 * (and the event feed) observe it once the clock has passed that instant, so tests advance a
 * simulated clock instead of sleeping.
 *
 * @param faults the starting fault settings; the engine can update them at runtime
 * @param fees the rail's own fees, booked by reconciliation
 * @param delays simulated timings for events that do not happen on the call's own thread
 */
public record SimulationConfig(FaultInjection faults, Fees fees, Delays delays) {

    public SimulationConfig {
        Objects.requireNonNull(faults, "faults");
        Objects.requireNonNull(fees, "fees");
        Objects.requireNonNull(delays, "delays");
    }

    public static SimulationConfig defaults(long seed) {
        return new SimulationConfig(FaultInjection.clean(seed), Fees.defaults(), Delays.defaults());
    }

    /** Flat processor fees in minor units, one amount per operation. */
    public record Fees(long chargeMinor, long refundMinor, long disputeMinor, long payoutMinor) {

        public Fees {
            requireNonNegative("chargeMinor", chargeMinor);
            requireNonNegative("refundMinor", refundMinor);
            requireNonNegative("disputeMinor", disputeMinor);
            requireNonNegative("payoutMinor", payoutMinor);
        }

        public static Fees defaults() {
            return new Fees(30, 0, 1500, 0);
        }

        private static void requireNonNegative(String name, long value) {
            if (value < 0) {
                throw new IllegalArgumentException(name + " must not be negative: " + value);
            }
        }
    }

    /**
     * Simulated rail timings.
     *
     * @param disputeOpen how long after an approved dispute-card charge the {@code dispute.opened}
     *     event becomes due
     * @param disputeResolve how long after {@code dispute.opened} the {@code dispute.won|lost} event
     *     becomes due
     * @param payout how long after submission a payout reaches {@code paid} or {@code failed}
     * @param timeoutHold how long the HTTP app holds the response of a timeout-injected call; it
     *     must exceed the client's read timeout so the caller sees the timeout
     */
    public record Delays(Duration disputeOpen, Duration disputeResolve, Duration payout, Duration timeoutHold) {

        public Delays {
            requireNonNegative("disputeOpen", disputeOpen);
            requireNonNegative("disputeResolve", disputeResolve);
            requireNonNegative("payout", payout);
            requireNonNegative("timeoutHold", timeoutHold);
        }

        public static Delays defaults() {
            return new Delays(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(30));
        }

        private static void requireNonNegative(String name, Duration value) {
            Objects.requireNonNull(value, name);
            if (value.isNegative()) {
                throw new IllegalArgumentException(name + " must not be negative: " + value);
            }
        }
    }
}
