package dev.ledgerline.api.sim;

import dev.ledgerline.sim.FaultInjection;

/**
 * The contract's {@code FaultInjection} shape as it travels over the simulator console
 * ({@code GET/PUT /sim-control/faults}) and over {@code /sim/v1/faults} (decision K25): the
 * contract's fields plus {@code payout_failure_rate} for the simulated bank rail.
 *
 * <p>The names are the wire names through the application's snake_case rendering; the required
 * fields mirror the schema, and the settlement fields and {@code payout_failure_rate} default to
 * zero when absent. {@link #toFaultInjection()} applies the simulator's own range and consistency
 * checks, so an impossible settings document is a {@code 400} rather than a silently stored one.
 */
public record SimFaults(
        Double declineRate,
        Double timeoutRate,
        Double errorRate,
        Long latencyP50Ms,
        Long latencyP99Ms,
        Double settlementDropRate,
        Double settlementDuplicateRate,
        Long settlementAmountSkewMinor,
        Integer settlementPhantomCount,
        Double payoutFailureRate,
        Long seed) {

    public static SimFaults from(FaultInjection faults) {
        return new SimFaults(faults.declineProbability(), faults.timeoutProbability(),
                faults.errorProbability(), faults.latencyP50Ms(), faults.latencyP99Ms(),
                faults.settlementDropProbability(), faults.settlementDuplicateProbability(),
                faults.settlementAmountSkewMinor(), faults.settlementPhantomCount(),
                faults.payoutFailureProbability(), faults.seed());
    }

    public FaultInjection toFaultInjection() {
        return new FaultInjection(
                required(declineRate, "decline_rate"),
                required(timeoutRate, "timeout_rate"),
                required(errorRate, "error_rate"),
                required(latencyP50Ms, "latency_p50_ms"),
                required(latencyP99Ms, "latency_p99_ms"),
                optional(settlementDropRate),
                optional(settlementDuplicateRate),
                optional(settlementAmountSkewMinor),
                optionalInt(settlementPhantomCount),
                optional(payoutFailureRate),
                required(seed, "seed"));
    }

    private static double required(Double value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static long required(Long value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static double optional(Double value) {
        return value == null ? 0 : value;
    }

    private static long optional(Long value) {
        return value == null ? 0 : value;
    }

    private static int optionalInt(Integer value) {
        return value == null ? 0 : value;
    }
}
