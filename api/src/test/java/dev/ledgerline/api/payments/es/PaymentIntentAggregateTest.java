package dev.ledgerline.api.payments.es;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.payments.ReviewStatus;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.Blocked;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.Canceled;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.ChargeApproved;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.ChargeDeclined;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.ChargeUnknown;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.Confirmed;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.Created;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.DisputeLost;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.DisputeOpened;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.DisputeWon;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.HeldForReview;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.Imported;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.RefundReleased;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.RefundReserved;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.RefundSucceeded;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.ReviewApproved;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.ReviewRejected;
import dev.ledgerline.api.payments.es.PaymentIntentEvent.Settled;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PaymentIntentAggregateTest {

    private static final String ID = "pi_1";
    private static final Instant START = Instant.parse("2026-11-01T12:00:00Z");
    private static final Created CREATED =
            new Created("mch_1", 1_000, CurrencyCode.CAD, "a book", Map.of("order", "7"));
    private static final Confirmed CONFIRMED = new Confirmed("visa", "4242", 12, 2099);
    private static final ChargeApproved APPROVED = new ChargeApproved(59, 1_000, "je_capture");

    @Test
    void aPaymentIsBuiltFromItsEvents() {
        PaymentIntentAggregate payment = after(CREATED, CONFIRMED, new ChargeUnknown(), APPROVED);

        assertEquals(ID, payment.id());
        assertEquals("mch_1", payment.merchantId());
        assertEquals(1_000, payment.amountMinor());
        assertEquals(Map.of("order", "7"), payment.metadata());
        assertEquals("4242", payment.pmLast4());
        assertEquals(PiState.SUCCEEDED, payment.status());
        assertEquals(ProcessorOutcome.APPROVED, payment.processorOutcome());
        assertEquals(59L, payment.feeMinor());
        assertEquals("je_capture", payment.captureEntryId());
        assertEquals(4, payment.seq());
        assertEquals(3, payment.version());
        assertEquals(at(1), payment.createdAt());
        assertEquals(at(4), payment.updatedAt());
    }

    @Test
    void numbersMustFollowEachOtherWithoutAGapOrARepeat() {
        PaymentIntentAggregate created = after(CREATED);

        assertRejected("event 3 can't follow event 1", created, new SequencedEvent(ID, 3, at(3), CONFIRMED));
        assertRejected("event 1 can't follow event 1", created, new SequencedEvent(ID, 1, at(1), CONFIRMED));
        assertRejected("event 2 can't follow event 0", PaymentIntentAggregate.empty(),
                new SequencedEvent(ID, 2, at(2), CREATED));
        assertRejected("belongs to pi_2", created, new SequencedEvent("pi_2", 2, at(2), CONFIRMED));
    }

    @Test
    void creatingIsTheFirstEventAndHappensOnce() {
        assertIllegal("must create the payment", PaymentIntentAggregate.empty(), CONFIRMED);
        assertIllegal("already created", after(CREATED), CREATED);
    }

    @Test
    void aRejectedEventLeavesTheStateUsable() {
        PaymentIntentAggregate created = after(CREATED);

        assertIllegal("succeed is not allowed in requires_payment_method", created, APPROVED);

        assertEquals(PiState.REQUIRES_PAYMENT_METHOD, created.status());
        assertNull(created.captureEntryId());
        assertEquals(PiState.CANCELED, apply(created, new Canceled()).status());
        assertEquals(PiState.REQUIRES_PAYMENT_METHOD, created.status());
    }

    @Test
    void aHeldPaymentCanNotBeChargedBeforeSomeoneApprovesIt() {
        PaymentIntentAggregate held = after(CREATED, CONFIRMED, new HeldForReview());

        assertEquals(PiState.PROCESSING, held.status());
        assertEquals(ReviewStatus.PENDING, held.reviewStatus());
        assertIllegal("waiting for a review", held, APPROVED);
        assertIllegal("waiting for a review", held, new ChargeDeclined("generic_decline"));
        assertIllegal("waiting for a review", held, new ChargeUnknown());
        assertIllegal("past the risk check", held, new Blocked("risk_blocked"));

        PaymentIntentAggregate approved = apply(held, new ReviewApproved());
        assertIllegal("not waiting for a review", approved, new ReviewApproved());
        assertIllegal("not waiting for a review", approved, new ReviewRejected("risk_rejected"));
        assertEquals(PiState.SUCCEEDED, apply(approved, APPROVED).status());

        PaymentIntentAggregate rejected = apply(held, new ReviewRejected("risk_rejected"));
        assertEquals(PiState.FAILED, rejected.status());
        assertEquals("risk_rejected", rejected.failureCode());
        assertNull(rejected.processorOutcome(), "the processor was never asked");
    }

    @Test
    void aRefundCanOnlyUseWhatIsLeft() {
        PaymentIntentAggregate payment = after(CREATED, CONFIRMED, APPROVED, new RefundReserved("re_1", 400));

        assertEquals(PiState.SUCCEEDED, payment.status(), "nothing is refunded before the processor says so");
        assertEquals(600, payment.refundableMinor());
        assertIllegal("can't reserve 601 of the 600 left", payment, new RefundReserved("re_2", 601));
        assertIllegal("can't reserve 0", payment, new RefundReserved("re_2", 0));
        assertIllegal("already open", payment, new RefundReserved("re_1", 1));
        assertIllegal("re_2 is not open", payment, new RefundSucceeded("re_2"));

        PaymentIntentAggregate released = apply(payment, new RefundReleased("re_1"));
        assertEquals(0, released.amountRefundedMinor());
        assertIllegal("re_1 is not open", released, new RefundReleased("re_1"));

        PaymentIntentAggregate refunded = apply(payment, new RefundSucceeded("re_1"));
        assertEquals(PiState.PARTIALLY_REFUNDED, refunded.status());
        assertEquals(400, refunded.amountRefundedMinor());

        PaymentIntentAggregate rest = apply(refunded, new RefundReserved("re_2", 600));
        assertEquals(PiState.REFUNDED, apply(rest, new RefundSucceeded("re_2")).status());
    }

    @Test
    void aPaymentIsFullyRefundedOnlyWhenNoRefundIsOpen() {
        PaymentIntentAggregate first = after(CREATED, CONFIRMED, APPROVED, new RefundReserved("re_1", 400),
                new RefundReserved("re_2", 600), new RefundSucceeded("re_1"));

        assertEquals(PiState.PARTIALLY_REFUNDED, first.status());
        assertEquals(0, first.refundableMinor());
        assertEquals(PiState.REFUNDED, apply(first, new RefundSucceeded("re_2")).status());

        PaymentIntentAggregate declined = apply(first, new RefundReleased("re_2"));
        assertEquals(PiState.PARTIALLY_REFUNDED, declined.status());
        assertEquals(600, declined.refundableMinor());
    }

    @Test
    void aRefundPaidBackDuringADisputeCountsOnceTheDisputeIsWon() {
        PaymentIntentAggregate disputed = after(CREATED, CONFIRMED, APPROVED, new RefundReserved("re_1", 400),
                new RefundReserved("re_2", 600), new DisputeOpened("dsp_1"), new RefundSucceeded("re_1"));

        assertEquals(PiState.DISPUTED, disputed.status());
        assertEquals(PiState.PARTIALLY_REFUNDED, disputed.statusBeforeDispute());
        assertEquals(PiState.PARTIALLY_REFUNDED, apply(disputed, new DisputeWon("dsp_1")).status());

        PaymentIntentAggregate both = apply(disputed, new RefundSucceeded("re_2"));
        assertEquals(PiState.REFUNDED, apply(both, new DisputeWon("dsp_1")).status());
        assertEquals(PiState.DISPUTE_LOST, apply(both, new DisputeLost("dsp_1")).status());

        PaymentIntentAggregate lost = apply(disputed, new DisputeLost("dsp_1"));
        assertEquals(PiState.DISPUTE_LOST, apply(lost, new RefundSucceeded("re_2")).status());
    }

    /** Such payments exist: they used to become refunded while another refund was still open. */
    @Test
    void aRefundedPaymentStaysRefundedWhenItsLastRefundIsAnswered() {
        PaymentIntentAggregate refunded = after(CREATED, imported(PiState.REFUNDED, 6, 1_000, Map.of("re_2", 600L)));

        assertEquals(PiState.REFUNDED, apply(refunded, new RefundSucceeded("re_2")).status());
        assertEquals(400, apply(refunded, new RefundReleased("re_2")).amountRefundedMinor());
    }

    @Test
    void aWonDisputeRestoresTheStatusAndKeepsTheNoteOfIt() {
        PaymentIntentAggregate disputed = after(CREATED, CONFIRMED, APPROVED, new RefundReserved("re_1", 400),
                new RefundSucceeded("re_1"), new RefundReserved("re_2", 100), new DisputeOpened("dsp_1"));

        assertEquals(PiState.PARTIALLY_REFUNDED, disputed.statusBeforeDispute());
        assertIllegal("a payment in disputed can't be refunded", disputed, new RefundReserved("re_3", 1));
        assertEquals(400, apply(disputed, new RefundReleased("re_2")).amountRefundedMinor());

        PaymentIntentAggregate won = apply(disputed, new DisputeWon("dsp_1"));
        assertEquals(PiState.PARTIALLY_REFUNDED, won.status());
        assertEquals(PiState.PARTIALLY_REFUNDED, won.statusBeforeDispute());
    }

    @Test
    void settlingChangesOnlyTheSettlementEntry() {
        PaymentIntentAggregate paid = after(CREATED, CONFIRMED, APPROVED);

        PaymentIntentAggregate settled = apply(paid, new Settled("je_settlement"));

        assertEquals("je_settlement", settled.settlementEntryId());
        assertEquals(paid.version(), settled.version());
        assertEquals(paid.updatedAt(), settled.updatedAt());
        assertIllegal("already settled", settled, new Settled("je_other"));
        assertIllegal("nothing was captured", after(CREATED, CONFIRMED), new Settled("je_settlement"));
    }

    @Test
    void anImportedStateContinuesLikeARecordedOne() {
        PaymentIntentAggregate payment = after(CREATED,
                imported(PiState.PARTIALLY_REFUNDED, 11, 700, Map.of("re_2", 300L)));

        assertEquals(PiState.PARTIALLY_REFUNDED, payment.status());
        assertEquals(11, payment.version());
        assertEquals(at(2), payment.updatedAt());
        assertEquals(at(1), payment.createdAt());

        PaymentIntentAggregate released = apply(payment, new RefundReleased("re_2"));
        assertEquals(400, released.amountRefundedMinor());
        assertEquals(12, released.version());
    }

    @Test
    void anImportCanCatchUpLaterButNeverGoBack() {
        PaymentIntentAggregate paid = after(CREATED, CONFIRMED, APPROVED);

        assertEquals(PiState.REFUNDED, apply(paid, imported(PiState.REFUNDED, 5, 1_000, Map.of())).status());
        assertEquals(PiState.SUCCEEDED, apply(paid, imported(PiState.SUCCEEDED, 2, 0, Map.of())).status());
        assertIllegal("no way leads from succeeded to processing", paid,
                imported(PiState.PROCESSING, 5, 0, Map.of()));
        assertIllegal("version 1 is older than 2", paid, imported(PiState.SUCCEEDED, 1, 0, Map.of()));

        PaymentIntentAggregate canceled = after(CREATED, new Canceled());
        assertIllegal("no way leads from canceled to succeeded", canceled,
                imported(PiState.SUCCEEDED, 5, 0, Map.of()));
    }

    /** From the start every status can be reached, from a disputed payment only the ones after it. */
    @Test
    void anImportReachesWhatTheStateMachineReaches() {
        for (PiState status : PiState.values()) {
            assertEquals(status, after(CREATED, imported(status, 9, 0, Map.of())).status());
        }
        PaymentIntentAggregate disputed = after(CREATED, CONFIRMED, APPROVED, new DisputeOpened("dsp_1"));
        for (PiState status : PiState.values()) {
            Imported event = imported(status, 9, 0, Map.of());
            switch (status) {
                case DISPUTED, SUCCEEDED, DISPUTE_LOST, PARTIALLY_REFUNDED, REFUNDED ->
                        assertEquals(status, apply(disputed, event).status());
                case REQUIRES_PAYMENT_METHOD, PROCESSING, FAILED, CANCELED ->
                        assertIllegal("no way leads from disputed", disputed, event);
            }
        }
    }

    private static Imported imported(PiState status, long version, long refunded, Map<String, Long> openRefunds) {
        return new Imported(status, "visa", "4242", 12, 2099, null, null, ProcessorOutcome.APPROVED, 59L, 1_000,
                refunded, null, "je_capture", null, version, openRefunds);
    }

    private static PaymentIntentAggregate after(PaymentIntentEvent... events) {
        PaymentIntentAggregate state = PaymentIntentAggregate.empty();
        for (PaymentIntentEvent event : events) {
            state = apply(state, event);
        }
        return state;
    }

    private static PaymentIntentAggregate apply(PaymentIntentAggregate state, PaymentIntentEvent event) {
        return state.apply(next(state, event));
    }

    private static SequencedEvent next(PaymentIntentAggregate state, PaymentIntentEvent event) {
        return new SequencedEvent(ID, state.seq() + 1, at(state.seq() + 1), event);
    }

    private static Instant at(long seq) {
        return START.plusSeconds(seq);
    }

    private static void assertIllegal(String problem, PaymentIntentAggregate state, PaymentIntentEvent event) {
        assertRejected(problem, state, next(state, event));
    }

    private static void assertRejected(String problem, PaymentIntentAggregate state, SequencedEvent event) {
        String message = assertThrows(IllegalPaymentEventException.class, () -> state.apply(event)).getMessage();
        assertTrue(message.contains(problem), message);
    }
}
