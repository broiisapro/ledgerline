package dev.ledgerline.sim.http;

import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.SimulationConfig;
import java.time.Duration;
import java.time.Instant;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Name;

/**
 * The simulator app's configuration under {@code processor-sim.*} (application.yaml): the seed, the
 * starting fault settings, the flat fees, the simulated delays and an optional pinned clock start.
 *
 * <p>The probability components are named {@code *Probability} because the ArchUnit money rule in
 * the api module bans any {@code double} field whose name contains {@code rate}; the property keys
 * and the JSON wire names keep the {@code *-rate} / {@code *_rate} spelling via {@link Name}.
 *
 * @param clockStart when set, the simulator's clock starts here instead of at the system time
 *     (tests and deterministic demos pin it); it still advances normally from that instant
 */
@ConfigurationProperties("processor-sim")
public record SimProperties(long seed, Injection injection, Fees fees, Delays delays, Instant clockStart) {

    public SimulationConfig toSimulationConfig() {
        return new SimulationConfig(
                new FaultInjection(
                        injection.declineProbability(),
                        injection.timeoutProbability(),
                        injection.errorProbability(),
                        injection.latencyP50Ms(),
                        injection.latencyP99Ms(),
                        injection.settlement().dropProbability(),
                        injection.settlement().duplicateProbability(),
                        injection.settlement().amountSkewMinor(),
                        injection.settlement().phantomCount(),
                        injection.payoutFailureProbability(),
                        seed),
                new SimulationConfig.Fees(fees.chargeMinor(), fees.refundMinor(), fees.disputeMinor(),
                        fees.payoutMinor()),
                new SimulationConfig.Delays(
                        Duration.ofMillis(delays.disputeOpenMs()),
                        Duration.ofMillis(delays.disputeResolveMs()),
                        Duration.ofMillis(delays.payoutMs()),
                        Duration.ofMillis(delays.timeoutHoldMs())));
    }

    public record Injection(
            @Name("decline-rate") double declineProbability,
            @Name("timeout-rate") double timeoutProbability,
            @Name("error-rate") double errorProbability,
            @Name("latency-p50-ms") long latencyP50Ms,
            @Name("latency-p99-ms") long latencyP99Ms,
            @Name("payout-failure-rate") double payoutFailureProbability,
            Settlement settlement) {
    }

    public record Settlement(
            @Name("drop-rate") double dropProbability,
            @Name("duplicate-rate") double duplicateProbability,
            @Name("amount-skew-minor") long amountSkewMinor,
            @Name("phantom-count") int phantomCount) {
    }

    public record Fees(long chargeMinor, long refundMinor, long disputeMinor, long payoutMinor) {
    }

    public record Delays(long disputeOpenMs, long disputeResolveMs, long payoutMs, long timeoutHoldMs) {
    }
}
