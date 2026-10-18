package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.core.CurrencyCode.USD;
import static dev.ledgerline.sim.ProcessorEngine.Codes.ACCOUNT_CLOSED;
import static dev.ledgerline.sim.ProcessorEngine.Codes.BANK_REJECTED;
import static dev.ledgerline.sim.ProcessorEngine.Codes.CHARGE_NOT_APPROVED;
import static dev.ledgerline.sim.ProcessorEngine.Codes.CHARGE_NOT_FOUND;
import static dev.ledgerline.sim.ProcessorEngine.Codes.CURRENCY_MISMATCH;
import static dev.ledgerline.sim.ProcessorEngine.Codes.DO_NOT_HONOR;
import static dev.ledgerline.sim.ProcessorEngine.Codes.REFUND_EXCEEDS_CHARGE;
import static dev.ledgerline.sim.ProcessorEngine.Codes.TEST_MODE_ONLY;
import static dev.ledgerline.sim.ProcessorEngine.Delivery.DELIVERED;
import static dev.ledgerline.sim.ProcessorEngine.Delivery.SERVER_ERROR;
import static dev.ledgerline.sim.ProcessorEngine.Delivery.TIMED_OUT;
import static dev.ledgerline.sim.ProcessorEngine.Outcome.APPROVED;
import static dev.ledgerline.sim.ProcessorEngine.Outcome.DECLINED;
import static dev.ledgerline.sim.ProcessorEngine.Outcome.FAILED;
import static dev.ledgerline.sim.ProcessorEngine.Outcome.PENDING;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static dev.ledgerline.sim.EngineFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.sim.ProcessorEngine.CardSummary;
import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import dev.ledgerline.sim.ProcessorEngine.PayoutRequest;
import dev.ledgerline.sim.ProcessorEngine.RefundRequest;
import dev.ledgerline.sim.ProcessorEngine.Result;
import dev.ledgerline.sim.SimulationConfig.Delays;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * FR-1.13: charges, refunds and payouts are idempotent on the caller's key, test-card rules decide
 * the baseline outcome, and a fault-injected timeout or 5xx never hides the true outcome from
 * lookup (FR-1.14).
 */
class SimulatedProcessorEngineTest {

    private final SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED));

    @Test
    void aSuccessTokenIsApprovedWithTheConfiguredFeeAndReducedCard() {
        Result result = engine.charge(ChargeRequest.of("k1", 10_000, CAD, "pm_test_visa"));

        assertThat(result.outcome()).isEqualTo(APPROVED);
        assertThat(result.processorRef()).startsWith("ch_");
        assertThat(result.processorFeeMinor()).isEqualTo(30);
        assertThat(result.delivery()).isEqualTo(DELIVERED);

        ProcessorEngine.Charge charge = engine.chargeByRef(result.processorRef()).orElseThrow();
        assertThat(charge.card()).isEqualTo(new CardSummary("visa", "4242", null, null));
        assertThat(charge.occurredAt()).isEqualTo(T0);
        assertThat(charge.amountMinor()).isEqualTo(10_000);
        assertThat(charge.currency()).isEqualTo(CAD);
        assertThat(charge.refundedMinor()).isZero();
    }

    @Test
    void declineCardsDeclineWithTheirDocumentedCodes() {
        Result generic = engine.charge(ChargeRequest.of("d1", 1_000, CAD, "pm_test_decline_generic"));
        Result funds = engine.charge(ChargeRequest.of("d2", 1_000, CAD, "pm_test_decline_insufficient_funds"));

        assertThat(generic.outcome()).isEqualTo(DECLINED);
        assertThat(generic.declineCode()).isEqualTo("card_declined");
        assertThat(generic.processorRef()).startsWith("ch_");
        assertThat(funds.outcome()).isEqualTo(DECLINED);
        assertThat(funds.declineCode()).isEqualTo("insufficient_funds");
        assertThat(engine.lookup("d1").orElseThrow().declineCode()).isEqualTo("card_declined");
    }

    @Test
    void anUnknownPaymentMethodIsATestModeOnlyRejection() {
        Result result = engine.charge(ChargeRequest.of("x1", 1_000, CAD, "5555555555554444"));

        assertThat(result.outcome()).isEqualTo(DECLINED);
        assertThat(result.declineCode()).isEqualTo(TEST_MODE_ONLY);
        assertThat(result.processorRef()).isNull();
        assertThat(engine.chargeByIdempotencyKey("x1").orElseThrow().card()).isNull();
        assertThat(engine.lookup("x1").orElseThrow().declineCode()).isEqualTo(TEST_MODE_ONLY);
    }

    @Test
    void aTimeoutChargeSucceedsOnTheRailAndResolvesByLookup() {
        Result first = engine.charge(ChargeRequest.of("t1", 2_500, CAD, "pm_test_timeout"));

        assertThat(first.outcome()).isEqualTo(APPROVED);
        assertThat(first.delivery()).isEqualTo(TIMED_OUT);

        Result lookup = engine.lookup("t1").orElseThrow();
        assertThat(lookup.outcome()).isEqualTo(APPROVED);
        assertThat(lookup.delivery()).isEqualTo(DELIVERED);
        assertThat(lookup.processorRef()).isEqualTo(first.processorRef());

        Result replay = engine.charge(ChargeRequest.of("t1", 2_500, CAD, "pm_test_timeout"));
        assertThat(replay.processorRef()).isEqualTo(first.processorRef());
        assertThat(replay.delivery()).isEqualTo(DELIVERED);
        assertThat(engine.chargeByRef(first.processorRef())).isPresent();
    }

    @Test
    void chargesRefundsAndPayoutsReplayWithTheSameReference() {
        Result charge = engine.charge(ChargeRequest.of("c1", 5_000, CAD, "pm_test_visa"));
        Result chargeReplay = engine.charge(ChargeRequest.of("c1", 5_000, CAD, "pm_test_visa"));
        assertThat(chargeReplay.processorRef()).isEqualTo(charge.processorRef());

        Result refund = engine.refund(RefundRequest.of("r1", charge.processorRef(), 1_000, CAD));
        Result refundReplay = engine.refund(RefundRequest.of("r1", charge.processorRef(), 1_000, CAD));
        assertThat(refund.outcome()).isEqualTo(APPROVED);
        assertThat(refundReplay.processorRef()).isEqualTo(refund.processorRef());
        assertThat(engine.chargeByRef(charge.processorRef()).orElseThrow().refundedMinor()).isEqualTo(1_000);

        Result payout = engine.payout(PayoutRequest.of("p1", 3_000, CAD, "bank_acct_1"));
        Result payoutReplay = engine.payout(PayoutRequest.of("p1", 3_000, CAD, "bank_acct_1"));
        assertThat(payout.outcome()).isEqualTo(PENDING);
        assertThat(payoutReplay.processorRef()).isEqualTo(payout.processorRef());
        assertThat(payoutReplay.outcome()).isEqualTo(PENDING);
    }

    @Test
    void refundsAreBoundedByTheChargeAndOnlyForApprovedCharges() {
        Result charge = engine.charge(ChargeRequest.of("c2", 10_000, CAD, "pm_test_visa"));

        assertThat(engine.refund(RefundRequest.of("r2", charge.processorRef(), 4_000, CAD)).outcome())
                .isEqualTo(APPROVED);
        Result tooMuch = engine.refund(RefundRequest.of("r3", charge.processorRef(), 7_000, CAD));
        assertThat(tooMuch.outcome()).isEqualTo(DECLINED);
        assertThat(tooMuch.declineCode()).isEqualTo(REFUND_EXCEEDS_CHARGE);
        assertThat(engine.refund(RefundRequest.of("r4", "ch_missing", 100, CAD)).declineCode())
                .isEqualTo(CHARGE_NOT_FOUND);
        assertThat(engine.refund(RefundRequest.of("r5", charge.processorRef(), 100, USD)).declineCode())
                .isEqualTo(CURRENCY_MISMATCH);

        Result declined = engine.charge(ChargeRequest.of("c3", 1_000, CAD, "pm_test_decline_generic"));
        assertThat(engine.refund(RefundRequest.of("r6", declined.processorRef(), 100, CAD)).declineCode())
                .isEqualTo(CHARGE_NOT_APPROVED);

        assertThat(engine.chargeByRef(charge.processorRef()).orElseThrow().refundedMinor()).isEqualTo(4_000);
    }

    @Test
    void payoutsResolveOnceTheClockPassesTheDelay() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);

        Result submitted = engine.payout(PayoutRequest.of("p1", 9_000, CAD, "bank_acct_1"));
        assertThat(submitted.outcome()).isEqualTo(PENDING);
        assertThat(engine.lookup("p1").orElseThrow().outcome()).isEqualTo(PENDING);

        clock.advance(Duration.ofSeconds(2));

        Result resolved = engine.lookup("p1").orElseThrow();
        assertThat(resolved.outcome()).isEqualTo(APPROVED);
        assertThat(resolved.processorRef()).isEqualTo(submitted.processorRef());
        assertThat(engine.payout(PayoutRequest.of("p1", 9_000, CAD, "bank_acct_1")).outcome())
                .isEqualTo(APPROVED);
    }

    @Test
    void aFailedPayoutCarriesTheBankRailsFailureCode() {
        FaultInjection alwaysFails = new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 1.0, SEED);
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(alwaysFails, clock);

        Result submitted = engine.payout(PayoutRequest.of("p1", 9_000, CAD, "bank_acct_1"));

        assertThat(submitted.outcome()).isEqualTo(PENDING);
        clock.advance(Duration.ofSeconds(2));
        Result resolved = engine.lookup("p1").orElseThrow();
        assertThat(resolved.outcome()).isEqualTo(FAILED);
        assertThat(resolved.declineCode()).isIn(BANK_REJECTED, ACCOUNT_CLOSED);
    }

    @Test
    void aDisputeCardSchedulesADisputeAtTheConfiguredDelays() {
        Result result = engine.charge(ChargeRequest.of("dp1", 7_500, CAD, "pm_test_dispute"));

        assertThat(result.outcome()).isEqualTo(APPROVED);
        ProcessorEngine.Dispute dispute = engine.chargeByRef(result.processorRef()).orElseThrow().dispute();
        assertThat(dispute).isNotNull();
        assertThat(dispute.processorRef()).startsWith("dp_");
        assertThat(dispute.chargeRef()).isEqualTo(result.processorRef());
        assertThat(dispute.amountMinor()).isEqualTo(7_500);
        assertThat(dispute.feeMinor()).isEqualTo(1_500);
        assertThat(dispute.openedAt()).isEqualTo(T0.plusSeconds(2));
        assertThat(dispute.resolvedAt()).isEqualTo(T0.plusSeconds(12));
    }

    @Test
    void aSuccessChargeNeverSchedulesADispute() {
        Result result = engine.charge(ChargeRequest.of("nd1", 1_000, CAD, "pm_test_visa"));
        assertThat(engine.chargeByRef(result.processorRef()).orElseThrow().dispute()).isNull();
    }

    @Test
    void aRefundFeeAndDisputeFeeComeFromTheConfiguredFees() {
        SimulationConfig.Fees fees = new SimulationConfig.Fees(10, 5, 2000, 1);
        SimulatedProcessorEngine engine = SimulatedProcessorEngine.withBundledTestCards(
                EngineFixtures.config(FaultInjection.clean(SEED), fees, Delays.defaults()), SimClock.at(T0));

        Result charge = engine.charge(ChargeRequest.of("f1", 1_000, CAD, "pm_test_visa"));
        assertThat(charge.processorFeeMinor()).isEqualTo(10);
        Result refund = engine.refund(RefundRequest.of("f2", charge.processorRef(), 100, CAD));
        assertThat(refund.processorFeeMinor()).isEqualTo(5);
    }

    @Test
    void latencyIsZeroWhenDisabledAndBoundedByTheConfiguredAnchors() {
        assertThat(engine.simulatedLatencyMillis("anything")).isZero();

        FaultInjection withLatency = new FaultInjection(0, 0, 0, 40, 120, 0, 0, 0, 0, SEED);
        SimulatedProcessorEngine engine = EngineFixtures.engine(withLatency);

        long first = engine.simulatedLatencyMillis("latency-key");
        assertThat(engine.simulatedLatencyMillis("latency-key")).isEqualTo(first);
        long below = 0;
        long above = 0;
        for (int i = 0; i < 200; i++) {
            long latency = engine.simulatedLatencyMillis("latency-" + i);
            assertThat(latency).isBetween(0L, 240L);
            if (latency <= 40) {
                below++;
            } else {
                above++;
            }
        }
        assertThat(below).isGreaterThan(50);
        assertThat(above).isGreaterThan(50);
    }

    @Test
    void amountsMustBePositiveMinorUnits() {
        assertThatThrownBy(() -> engine.charge(ChargeRequest.of("z1", 0, CAD, "pm_test_visa")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.refund(RefundRequest.of("z2", "ch_x", -1, CAD)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.payout(PayoutRequest.of("z3", 0, CAD, "bank_acct_1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKeyCannotBeReusedForAnotherKindOfOperation() {
        engine.charge(ChargeRequest.of("shared", 100, CAD, "pm_test_visa"));
        assertThatThrownBy(() -> engine.refund(RefundRequest.of("shared", "ch_x", 100, CAD)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lookupIsEmptyUntilTheRailHasSeenTheKey() {
        assertThat(engine.lookup("never-seen")).isEmpty();
    }

    @Test
    void updatingFaultsChangesTheDrawsForNewKeysOnly() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED));
        Result before = engine.charge(ChargeRequest.of("u1", 100, CAD, "pm_test_visa"));
        assertThat(before.outcome()).isEqualTo(APPROVED);

        engine.updateFaults(new FaultInjection(1.0, 0, 0, 0, 0, 0, 0, 0, 0, SEED));

        assertThat(engine.charge(ChargeRequest.of("u2", 100, CAD, "pm_test_visa")).outcome())
                .isEqualTo(DECLINED);
        assertThat(engine.lookup("u1").orElseThrow().outcome()).isEqualTo(APPROVED);
    }

    @Test
    void aServerErrorDeliveryStillRecordsTheCharge() {
        FaultInjection allErrors = new FaultInjection(0, 0, 1.0, 0, 0, 0, 0, 0, 0, SEED);
        SimulatedProcessorEngine engine = EngineFixtures.engine(allErrors);

        Result first = engine.charge(ChargeRequest.of("e1", 100, CAD, "pm_test_visa"));
        assertThat(first.outcome()).isEqualTo(APPROVED);
        assertThat(first.delivery()).isEqualTo(SERVER_ERROR);
        assertThat(engine.lookup("e1").orElseThrow().outcome()).isEqualTo(APPROVED);
    }

    @Test
    void aRandomDeclineUsesTheDocumentedGenericCode() {
        FaultInjection allDeclines = new FaultInjection(1.0, 0, 0, 0, 0, 0, 0, 0, 0, SEED);
        SimulatedProcessorEngine engine = EngineFixtures.engine(allDeclines);

        Result declined = engine.charge(ChargeRequest.of("rd1", 100, CAD, "pm_test_visa"));
        assertThat(declined.outcome()).isEqualTo(DECLINED);
        assertThat(declined.declineCode()).isEqualTo(DO_NOT_HONOR);
    }
}
