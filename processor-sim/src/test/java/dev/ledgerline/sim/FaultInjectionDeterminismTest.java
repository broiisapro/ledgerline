package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.sim.ProcessorEngine.Delivery.SERVER_ERROR;
import static dev.ledgerline.sim.ProcessorEngine.Delivery.TIMED_OUT;
import static dev.ledgerline.sim.ProcessorEngine.Outcome.APPROVED;
import static dev.ledgerline.sim.ProcessorEngine.Outcome.DECLINED;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import dev.ledgerline.sim.ProcessorEngine.Result;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * FR-1.13: fault injection is deterministic given the seed, and because every draw is derived from
 * the caller's key, the results do not depend on the order the calls arrive in.
 */
class FaultInjectionDeterminismTest {

    private static final FaultInjection MIXED = new FaultInjection(0.2, 0.1, 0.1, 3, 9, 0, 0, 0, 0.2, SEED);

    @Test
    void theSameSeedProducesIdenticalResultsRegardlessOfCallOrder() {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            keys.add("key-" + i);
        }
        SimulatedProcessorEngine forward = EngineFixtures.engine(MIXED);
        SimulatedProcessorEngine backward = EngineFixtures.engine(MIXED);

        Map<String, String> forwardResults = new LinkedHashMap<>();
        for (String key : keys) {
            forwardResults.put(key, describe(forward.charge(request(key, keys.indexOf(key)))));
        }
        Map<String, String> backwardResults = new LinkedHashMap<>();
        for (int i = keys.size() - 1; i >= 0; i--) {
            String key = keys.get(i);
            backwardResults.put(key, describe(backward.charge(request(key, i))));
        }

        assertThat(backwardResults).isEqualTo(forwardResults);
        for (String key : keys) {
            assertThat(backward.simulatedLatencyMillis(key))
                    .isEqualTo(forward.simulatedLatencyMillis(key));
            assertThat(backward.lookup(key)).isEqualTo(forward.lookup(key));
        }
    }

    @Test
    void aDifferentSeedProducesDifferentOutcomes() {
        FaultInjection first = new FaultInjection(0.5, 0, 0, 0, 0, 0, 0, 0, 0, SEED);
        FaultInjection second = first.withSeed(SEED + 1);

        List<String> firstRun = new ArrayList<>();
        SimulatedProcessorEngine one = EngineFixtures.engine(first);
        for (int i = 0; i < 64; i++) {
            firstRun.add(one.charge(request("k" + i, i)).outcome().name());
        }
        List<String> secondRun = new ArrayList<>();
        SimulatedProcessorEngine two = EngineFixtures.engine(second);
        for (int i = 0; i < 64; i++) {
            secondRun.add(two.charge(request("k" + i, i)).outcome().name());
        }

        assertThat(firstRun).contains(DECLINED.name());
        assertThat(secondRun).isNotEqualTo(firstRun);
    }

    @Test
    void aRateOfOneAppliesToEveryCharge() {
        SimulatedProcessorEngine declines = EngineFixtures.engine(new FaultInjection(1, 0, 0, 0, 0, 0, 0, 0, 0, SEED));
        SimulatedProcessorEngine timeouts = EngineFixtures.engine(new FaultInjection(0, 1, 0, 0, 0, 0, 0, 0, 0, SEED));
        SimulatedProcessorEngine errors = EngineFixtures.engine(new FaultInjection(0, 0, 1, 0, 0, 0, 0, 0, 0, SEED));

        for (int i = 0; i < 5; i++) {
            assertThat(declines.charge(request("d" + i, i)).outcome()).isEqualTo(DECLINED);
            Result timedOut = timeouts.charge(request("t" + i, i));
            assertThat(timedOut.outcome()).isEqualTo(APPROVED);
            assertThat(timedOut.delivery()).isEqualTo(TIMED_OUT);
            Result errored = errors.charge(request("e" + i, i));
            assertThat(errored.outcome()).isEqualTo(APPROVED);
            assertThat(errored.delivery()).isEqualTo(SERVER_ERROR);
        }
    }

    @Test
    void everyTimedOutChargeIsResolvableByLookup() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(new FaultInjection(0, 1, 0, 0, 0, 0, 0, 0, 0, SEED));

        for (int i = 0; i < 5; i++) {
            Result first = engine.charge(request("t" + i, i));
            Result lookup = engine.lookup("t" + i).orElseThrow();
            assertThat(lookup.outcome()).isEqualTo(APPROVED);
            assertThat(lookup.processorRef()).isEqualTo(first.processorRef());
        }
    }

    @Test
    void processorReferencesAndIdsAreStableAcrossEngineInstances() {
        SimulatedProcessorEngine one = EngineFixtures.engine(MIXED);
        SimulatedProcessorEngine two = EngineFixtures.engine(MIXED);

        assertThat(one.charge(request("stable", 1)).processorRef())
                .isEqualTo(two.charge(request("stable", 1)).processorRef());
    }

    private static ChargeRequest request(String key, int index) {
        return ChargeRequest.of(key, 1_000 + index, CAD, "pm_test_visa");
    }

    private static String describe(Result result) {
        return result.outcome() + "|" + result.processorRef() + "|" + result.processorFeeMinor() + "|"
                + result.declineCode() + "|" + result.delivery();
    }
}
