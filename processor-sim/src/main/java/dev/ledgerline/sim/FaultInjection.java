package dev.ledgerline.sim;

/**
 * Deterministic fault injection for the simulated processor (FR-1.13): every draw is derived from
 * the {@code seed} and the caller's idempotency key, so the same settings produce the same stream of
 * outcomes and a failing run can be replayed exactly.
 *
 * <p>The field names avoid "rate" on purpose: the ArchUnit rule that bans floating-point money
 * fields matches any field whose name contains {@code rate}, and probabilities are not money. The
 * wire names are {@code decline_rate}, {@code timeout_rate}, {@code error_rate}, {@code
 * latency_p50_ms}, {@code latency_p99_ms}, {@code settlement_drop_rate}, {@code
 * settlement_duplicate_rate}, {@code settlement_amount_skew_minor} and {@code
 * settlement_phantom_count}, matching the contract's {@code FaultInjection} schema, plus {@code
 * payout_failure_rate} for the simulated bank rail.
 *
 * @param declineProbability probability that a charge on a success card is randomly declined
 * @param timeoutProbability probability that a call is answered too late to be received; the
 *     operation still succeeds on the engine side and is resolved by lookup
 * @param errorProbability probability that a call is answered with a 5xx; as with a timeout, the
 *     operation still succeeds on the engine side
 * @param latencyP50Ms the latency half of all calls are at or below (0 disables the sleep)
 * @param latencyP99Ms the latency 99% of calls are at or below
 * @param settlementDropProbability probability that a settlement record is dropped from the CSV
 * @param settlementDuplicateProbability probability that a settlement record is duplicated
 * @param settlementAmountSkewMinor minor-unit amount applied to at most one settlement record per
 *     business date when non-zero
 * @param settlementPhantomCount number of records added to the CSV per business date that exist
 *     nowhere in the ledger (decision K39: the {@code MISSING_IN_LEDGER} break)
 * @param payoutFailureProbability probability that the simulated bank rail fails a payout
 * @param seed the master seed; every per-key draw is derived from it
 */
public record FaultInjection(
        double declineProbability,
        double timeoutProbability,
        double errorProbability,
        long latencyP50Ms,
        long latencyP99Ms,
        double settlementDropProbability,
        double settlementDuplicateProbability,
        long settlementAmountSkewMinor,
        int settlementPhantomCount,
        double payoutFailureProbability,
        long seed) {

    /** The largest phantom count accepted; a corruption knob is not a bulk import. */
    public static final int MAX_PHANTOM_COUNT = 100;

    public FaultInjection {
        requireProbability("declineProbability", declineProbability);
        requireProbability("timeoutProbability", timeoutProbability);
        requireProbability("errorProbability", errorProbability);
        requireProbability("settlementDropProbability", settlementDropProbability);
        requireProbability("settlementDuplicateProbability", settlementDuplicateProbability);
        requireProbability("payoutFailureProbability", payoutFailureProbability);
        if (latencyP50Ms < 0) {
            throw new IllegalArgumentException("latencyP50Ms must not be negative: " + latencyP50Ms);
        }
        if (latencyP99Ms < latencyP50Ms) {
            throw new IllegalArgumentException(
                    "latencyP99Ms (" + latencyP99Ms + ") must not be below latencyP50Ms (" + latencyP50Ms + ")");
        }
        if (settlementAmountSkewMinor < 0) {
            throw new IllegalArgumentException(
                    "settlementAmountSkewMinor must not be negative: " + settlementAmountSkewMinor);
        }
        if (settlementPhantomCount < 0 || settlementPhantomCount > MAX_PHANTOM_COUNT) {
            throw new IllegalArgumentException("settlementPhantomCount must be between 0 and "
                    + MAX_PHANTOM_COUNT + ": " + settlementPhantomCount);
        }
    }

    /**
     * The shape before decision K39 added the phantom count: identical fields in the same order,
     * with no phantom records. Kept so existing callers and fixtures do not need a dummy argument.
     */
    public FaultInjection(double declineProbability, double timeoutProbability, double errorProbability,
            long latencyP50Ms, long latencyP99Ms, double settlementDropProbability,
            double settlementDuplicateProbability, long settlementAmountSkewMinor,
            double payoutFailureProbability, long seed) {
        this(declineProbability, timeoutProbability, errorProbability, latencyP50Ms, latencyP99Ms,
                settlementDropProbability, settlementDuplicateProbability, settlementAmountSkewMinor, 0,
                payoutFailureProbability, seed);
    }

    /** No faults, only a seed: the deterministic baseline. */
    public static FaultInjection clean(long seed) {
        return new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, seed);
    }

    /** A copy with a different seed, for tests and the fault-control endpoint. */
    public FaultInjection withSeed(long newSeed) {
        return new FaultInjection(declineProbability, timeoutProbability, errorProbability,
                latencyP50Ms, latencyP99Ms, settlementDropProbability, settlementDuplicateProbability,
                settlementAmountSkewMinor, settlementPhantomCount, payoutFailureProbability, newSeed);
    }

    private static void requireProbability(String name, double value) {
        if (Double.isNaN(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException(name + " must be in [0, 1]: " + value);
        }
    }
}
