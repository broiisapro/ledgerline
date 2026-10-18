package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.core.CurrencyCode.EUR;
import static dev.ledgerline.core.CurrencyCode.JPY;
import static dev.ledgerline.core.CurrencyCode.USD;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static dev.ledgerline.sim.EngineFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import dev.ledgerline.sim.ProcessorEngine.Event;
import dev.ledgerline.sim.ProcessorEngine.PayoutRequest;
import dev.ledgerline.sim.ProcessorEngine.RefundRequest;
import dev.ledgerline.sim.ProcessorEngine.Result;
import dev.ledgerline.sim.SimulationConfig.Delays;
import dev.ledgerline.sim.SimulationConfig.Fees;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * FR-1.13: a whole simulated day is replayable. The same seed and the same script produce
 * byte-identical results, events and settlement files; a different seed produces a different stream
 * of fault outcomes. More than two hundred operations run across CAD, USD, EUR and JPY with every
 * fault class switched on, including settlement corruption.
 */
class ScriptedDayDeterminismTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 10, 17);
    private static final FaultInjection FAULTS = new FaultInjection(
            0.10, 0.05, 0.05, 0, 0, 0.05, 0.05, 25, 0.20, SEED);
    private static final String[] PAYMENT_METHODS = {
            "pm_test_visa",
            "pm_test_decline_generic",
            "pm_test_timeout",
            "pm_test_dispute",
            "4000000000009995",
    };
    private static final CurrencyCode[] CURRENCIES = {CAD, USD, EUR, JPY};

    @Test
    void theSameSeedReplaysTheDayExactlyAndADifferentSeedDoesNot() {
        DayRun first = runDay(SEED);
        DayRun replay = runDay(SEED);
        DayRun otherSeed = runDay(SEED + 1);

        assertThat(first.results()).hasSizeGreaterThanOrEqualTo(200);
        assertThat(replay).isEqualTo(first);
        assertThat(replay.settlementCsv()).isEqualTo(first.settlementCsv());

        assertThat(otherSeed.outcomeSequence()).isNotEqualTo(first.outcomeSequence());
        assertThat(otherSeed.events()).isNotEqualTo(first.events());
        assertThat(otherSeed.settlementCsv()).isNotEqualTo(first.settlementCsv());
    }

    @Test
    void theScriptedDayActuallyExercisesEveryFaultClass() {
        DayRun run = runDay(SEED);
        List<String> descriptions = List.copyOf(run.results().values());

        assertThat(descriptions).anySatisfy(value -> assertThat(value).contains("delivery=TIMED_OUT"));
        assertThat(descriptions).anySatisfy(value -> assertThat(value).contains("delivery=SERVER_ERROR"));
        assertThat(descriptions).anySatisfy(value -> assertThat(value).contains("outcome=DECLINED"));
        assertThat(descriptions).anySatisfy(value -> assertThat(value).contains("outcome=PENDING"));
        assertThat(run.events()).anySatisfy(event -> assertThat(event).contains("dispute.opened"));
        assertThat(run.settlementCsv()).contains("CHARGE").contains("REFUND").contains("PAYOUT");
    }

    private static DayRun runDay(long seed) {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = new SimulatedProcessorEngine(
                new SimulationConfig(FAULTS.withSeed(seed), Fees.defaults(),
                        new Delays(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(2),
                                Duration.ofSeconds(30))),
                clock, TestCardAllowlist.fromClasspath());

        Map<String, String> results = new LinkedHashMap<>();
        List<String> approvedCharges = new ArrayList<>();
        for (int index = 0; index < 140; index++) {
            String key = "day-charge-" + index;
            Result result = engine.charge(new ChargeRequest(
                    key,
                    100L + index,
                    CURRENCIES[index % CURRENCIES.length],
                    PAYMENT_METHODS[index % PAYMENT_METHODS.length],
                    "pi_" + index,
                    "mch_" + (index % 3),
                    null));
            results.put(key, describe(result));
            if (result.outcome() == ProcessorEngine.Outcome.APPROVED && result.processorRef() != null) {
                approvedCharges.add(result.processorRef());
            }
            if (index % 10 == 9) {
                clock.advance(Duration.ofMinutes(7));
            }
        }
        for (int index = 0; index < 40; index++) {
            String chargeRef = approvedCharges.get(index % approvedCharges.size());
            String key = "day-refund-" + index;
            results.put(key, describe(engine.refund(new RefundRequest(
                    key, chargeRef, 50L + index, CURRENCIES[index % CURRENCIES.length], "re_" + index,
                    "mch_" + (index % 3)))));
        }
        for (int index = 0; index < 40; index++) {
            String key = "day-payout-" + index;
            results.put(key, describe(engine.payout(new PayoutRequest(
                    key, 1_000L + index, CURRENCIES[index % CURRENCIES.length], "bank_acct_" + (index % 3),
                    "po_" + index, "mch_" + (index % 3)))));
        }

        clock.advance(Duration.ofHours(6));

        List<String> events = new ArrayList<>();
        String cursor = null;
        while (true) {
            List<Event> page = engine.events(cursor, 50);
            if (page.isEmpty()) {
                break;
            }
            page.forEach(event -> events.add(describe(event)));
            cursor = page.getLast().id();
        }

        return new DayRun(results, events, engine.settlementCsv(BUSINESS_DATE));
    }

    private static String describe(Result result) {
        return "outcome=" + result.outcome() + "|ref=" + result.processorRef() + "|fee="
                + result.processorFeeMinor() + "|decline=" + result.declineCode() + "|delivery="
                + result.delivery();
    }

    private static String describe(Event event) {
        return event.id() + "|" + event.type() + "|" + event.occurredAt() + "|" + new TreeMap<>(event.data());
    }

    private record DayRun(Map<String, String> results, List<String> events, String settlementCsv) {

        List<String> outcomeSequence() {
            return results.values().stream()
                    .map(description -> description.replaceAll("\\|ref=[^|]*", ""))
                    .toList();
        }
    }
}
