package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.core.CurrencyCode.JPY;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static dev.ledgerline.sim.EngineFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import dev.ledgerline.sim.ProcessorEngine.PayoutRequest;
import dev.ledgerline.sim.ProcessorEngine.RefundRequest;
import dev.ledgerline.sim.ProcessorEngine.Result;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * FR-1.23: the settlement file of a UTC business date carries exactly the settled records with
 * {@code net = gross − fee}, is byte-identical for the same seed and inputs, and is corrupted
 * deterministically when the fault settings say so.
 */
class SettlementFileTest {

    private static final LocalDate DATE = LocalDate.of(2026, 10, 17);

    @Test
    void theFileCarriesChargeRefundDisputeReversalAndPayoutRows() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);
        Result charge = engine.charge(new ChargeRequest("c1", 10_000, CAD, "pm_test_visa", "pi_1", "mch_1", null));
        Result refund = engine.refund(new RefundRequest("r1", charge.processorRef(), 2_500, CAD, "re_1", "mch_1"));
        Result payout = engine.payout(new PayoutRequest("p1", 5_000, CAD, "bank_acct_1", "po_1", "mch_1"));
        Result disputed = engine.charge(new ChargeRequest("d1", 7_500, CAD, "pm_test_dispute", "pi_2", "mch_1", null));
        clock.advance(Duration.ofSeconds(12));

        String csv = engine.settlementCsv(DATE);
        List<String> rows = csv.lines().toList();
        String disputeRef = engine.chargeByRef(disputed.processorRef()).orElseThrow().dispute().processorRef();
        boolean won = engine.chargeByRef(disputed.processorRef()).orElseThrow().dispute().won();

        assertThat(rows.getFirst()).isEqualTo(SettlementCsv.HEADER);
        assertThat(rows).contains(
                "2026-10-17,CHARGE," + charge.processorRef() + ",c1,pi_1,mch_1,CAD,10000,30,9970,"
                        + "2026-10-17T12:00:00Z",
                "2026-10-17,REFUND," + refund.processorRef() + ",r1,re_1,mch_1,CAD,-2500,0,-2500,"
                        + "2026-10-17T12:00:00Z",
                "2026-10-17,PAYOUT," + payout.processorRef() + ",p1,po_1,mch_1,CAD,-5000,0,-5000,"
                        + "2026-10-17T12:00:02Z",
                "2026-10-17,DISPUTE," + disputeRef + ",d1,pi_2,mch_1,CAD,-7500,1500,-9000,"
                        + "2026-10-17T12:00:02Z");
        if (won) {
            assertThat(rows).contains(
                    "2026-10-17,DISPUTE_REVERSAL," + disputeRef + ",d1,pi_2,mch_1,CAD,7500,0,7500,"
                            + "2026-10-17T12:00:12Z");
            assertThat(rows).hasSize(7);
        } else {
            assertThat(rows).hasSize(6);
        }
        assertThat(rows).allSatisfy(row -> {
            if (!row.equals(SettlementCsv.HEADER)) {
                String[] fields = row.split(",", -1);
                assertThat(Long.parseLong(fields[9])).isEqualTo(Long.parseLong(fields[7]) - Long.parseLong(fields[8]));
            }
        });
    }

    @Test
    void declinedAndRejectedChargesAndFailedPayoutsDoNotSettle() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);
        engine.charge(ChargeRequest.of("declined", 1_000, CAD, "pm_test_decline_generic"));
        engine.charge(ChargeRequest.of("rejected", 1_000, CAD, "5555555555554444"));
        clock.advance(Duration.ofSeconds(2));

        assertThat(engine.settlementCsv(DATE).lines()).hasSize(1);

        FaultInjection alwaysFails = new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 1.0, SEED);
        SimClock failClock = SimClock.at(T0);
        SimulatedProcessorEngine failingRail = EngineFixtures.engine(alwaysFails, failClock);
        failingRail.payout(PayoutRequest.of("failed-payout", 1_000, CAD, "bank_acct_1"));
        failClock.advance(Duration.ofSeconds(2));

        assertThat(failingRail.settlementCsv(DATE).lines()).hasSize(1);
    }

    @Test
    void aDisputeThatHasNotOpenedYetLeavesOnlyItsChargeInTheFile() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), SimClock.at(T0));
        engine.charge(ChargeRequest.of("d1", 7_500, CAD, "pm_test_dispute"));

        String csv = engine.settlementCsv(DATE);

        assertThat(csv).contains(",CHARGE,").doesNotContain(",DISPUTE,");
    }

    @Test
    void jpyAmountsStayInMinorUnits() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), SimClock.at(T0));
        Result charge = engine.charge(ChargeRequest.of("j1", 1_000, JPY, "pm_test_visa"));

        assertThat(engine.settlementCsv(DATE))
                .contains(",JPY,1000,30,970,")
                .contains(charge.processorRef());
    }

    @Test
    void theSameInputsAndSeedProduceByteIdenticalFiles() {
        String first = scriptedDay();
        String second = scriptedDay();

        assertThat(second).isEqualTo(first);
        assertThat(first).startsWith(SettlementCsv.HEADER);
    }

    @Test
    void corruptionIsAppliedThroughTheEngine() {
        FaultInjection dropping = new FaultInjection(0, 0, 0, 0, 0, 1.0, 0, 0, 0, SEED);
        SimulatedProcessorEngine dropped = EngineFixtures.engine(dropping, SimClock.at(T0));
        dropped.charge(ChargeRequest.of("c1", 10_000, CAD, "pm_test_visa"));

        assertThat(dropped.settlementCsv(DATE).lines()).hasSize(1);

        FaultInjection skewing = new FaultInjection(0, 0, 0, 0, 0, 0, 0, 100, 0, SEED);
        SimulatedProcessorEngine skewed = EngineFixtures.engine(skewing, SimClock.at(T0));
        skewed.charge(ChargeRequest.of("c1", 10_000, CAD, "pm_test_visa"));

        assertThat(skewed.settlementCsv(DATE)).satisfiesAnyOf(
                csv -> assertThat(csv).contains(",CAD,10100,30,10070,"),
                csv -> assertThat(csv).contains(",CAD,9900,30,9870,"));
    }

    @Test
    void phantomCorruptionAddsAFileRecordTheEngineHasNeverSeen() {
        FaultInjection phantom = new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 1, 0, SEED);
        SimulatedProcessorEngine engine = EngineFixtures.engine(phantom, SimClock.at(T0));
        Result charge = engine.charge(ChargeRequest.of("c1", 10_000, CAD, "pm_test_visa"));

        String csv = engine.settlementCsv(DATE);

        assertThat(csv.lines()).hasSize(3);
        assertThat(csv).contains(charge.processorRef());
        List<String> phantomRows = csv.lines()
                .filter(row -> !row.startsWith("settlement_date") && !row.contains(charge.processorRef()))
                .toList();
        assertThat(phantomRows).hasSize(1);
        String[] fields = phantomRows.getFirst().split(",", -1);
        assertThat(fields[1]).isEqualTo("CHARGE");
        assertThat(fields[2]).startsWith("ch_");
        assertThat(fields[3]).startsWith("ik_");
        assertThat(fields[5]).isEqualTo("mch_phantom");
        assertThat(fields[6]).isEqualTo("CAD");
        assertThat(Long.parseLong(fields[9])).isEqualTo(Long.parseLong(fields[7]) - Long.parseLong(fields[8]));
    }

    @Test
    void aBusinessDateWithNoActivityStillServesTheHeader() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), SimClock.at(T0));
        engine.charge(ChargeRequest.of("c1", 1_000, CAD, "pm_test_visa"));

        assertThat(engine.settlementCsv(LocalDate.of(2026, 10, 16))).isEqualTo(SettlementCsv.HEADER + "\r\n");
    }

    private static String scriptedDay() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);
        Result first = engine.charge(new ChargeRequest("c1", 10_000, CAD, "pm_test_visa", "pi_1", "mch_1", null));
        engine.refund(new RefundRequest("r1", first.processorRef(), 2_500, CAD, "re_1", "mch_1"));
        engine.charge(new ChargeRequest("d1", 7_500, CAD, "pm_test_dispute", "pi_2", "mch_1", null));
        engine.payout(new PayoutRequest("p1", 5_000, CAD, "bank_acct_1", "po_1", "mch_1"));
        clock.advance(Duration.ofSeconds(12));
        return engine.settlementCsv(DATE);
    }
}
