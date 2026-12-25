package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.disputes.DisputeEventListener;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.payments.es.PaymentEventJson;
import dev.ledgerline.api.payments.es.PaymentIntentAggregate;
import dev.ledgerline.api.payments.es.PaymentIntentEvent;
import dev.ledgerline.api.payments.es.PaymentReplay;
import dev.ledgerline.api.processor.ProcessorClient.ChargeOutcome;
import dev.ledgerline.api.processor.ProcessorClient.ChargeStatus;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.api.processor.ProcessorClient.RefundOutcome;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;

/**
 * Every change of a payment is an event, and the row is always what the events give. After each
 * test all rows are compared with a replay, column by column.
 */
@AutoConfigureMockMvc
class PaymentEventWritesIT extends RefundTestBase {

    private static final PaymentConfirmations.ConfirmCommand VISA =
            new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null);
    private static final PaymentConfirmations.ConfirmCommand DECLINED =
            new PaymentConfirmations.ConfirmCommand("pm_test_decline_generic", null, null, null);

    @Autowired
    private ApplicationContext context;

    @Autowired
    private PaymentReviews reviews;

    @Autowired
    private PaymentEvents events;

    @Autowired
    private DisputeEventListener disputes;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private Clock clock;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void aMerchantWithFunds() {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
    }

    @AfterEach
    void everyRowIsWhatItsEventsGive() {
        assertEquals(List.of(), PaymentReplay.differences(dsl,
                PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.merchantId().value())));
    }

    @Test
    void aPaymentIsCanceled() {
        String id = created();
        intents.cancel(merchant.merchantId(), id, null);
        assertEquals(List.of("created", "canceled"), types(id));
    }

    @Test
    void aPaymentIsChargedDisputedAndSettled() {
        String id = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        String entry = intents.require(merchant.merchantId(), id).captureEntryId();
        assertTrue(transactions.inTransaction(() -> intents.recordSettled(id, entry)));
        assertFalse(transactions.inTransaction(() -> intents.recordSettled(id, entry)), "it settles once");
        String dispute = "dp_" + UUID.randomUUID();
        dispute(id, "dispute.opened", dispute);
        dispute(id, "dispute.won", dispute);
        assertEquals(List.of("created", "confirmed", "charge_approved", "settled", "dispute_opened", "dispute_won"),
                types(id));

        String lost = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        String secondDispute = "dp_" + UUID.randomUUID();
        dispute(lost, "dispute.opened", secondDispute);
        dispute(lost, "dispute.lost", secondDispute);
        assertEquals(List.of("created", "confirmed", "charge_approved", "dispute_opened", "dispute_lost"),
                types(lost));
    }

    @Test
    void aPaymentIsDeclined() {
        String id = created();
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), id, DECLINED);
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        transactions.inTransaction(() -> confirmations.finish(attempt, call));
        assertEquals(List.of("created", "confirmed", "charge_declined"), types(id));
    }

    @Test
    void aLostAnswerIsResolvedLater() {
        String id = created();
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), id, VISA);
        transactions.inTransaction(() -> confirmations.finish(attempt,
                new PaymentConfirmations.ChargeCall(new ChargeOutcome.Unknown("timeout"), 5)));
        transactions.inTransaction(() -> confirmations.resolve(attempt.completion(),
                new ChargeStatus("ch_" + UUID.randomUUID(), ProcessorOutcome.APPROVED, null, 30)));
        assertEquals(List.of("created", "confirmed", "charge_unknown", "charge_approved"), types(id));
    }

    @Test
    void theRiskCheckBlocksOrHoldsAPayment() {
        String blocked = created();
        transactions.inTransaction(() -> reviews.block(merchant.merchantId(), blocked, VISA));
        assertEquals(List.of("created", "confirmed", "blocked"), types(blocked));

        String rejected = created();
        transactions.inTransaction(() -> reviews.hold(merchant.merchantId(), rejected, VISA));
        transactions.inTransaction(() -> reviews.reject(merchant.merchantId(), rejected));
        assertEquals(List.of("created", "confirmed", "held_for_review", "review_rejected"), types(rejected));

        String approved = created();
        transactions.inTransaction(() -> reviews.hold(merchant.merchantId(), approved, VISA));
        PaymentConfirmations.ChargeAttempt attempt =
                reviews.approve(merchant.merchantId(), approved).orElseThrow();
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        transactions.inTransaction(() -> confirmations.finish(attempt, call));
        assertEquals(List.of("created", "confirmed", "held_for_review", "review_approved", "charge_approved"),
                types(approved));
    }

    @Test
    void refundsNameTheRefundTheyBelongTo() {
        String id = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        Refunds.RefundPreparation first = refunds.prepare(merchant.merchantId(), id, 6_000L, null);
        Refunds.RefundPreparation second = refunds.prepare(merchant.merchantId(), id, 4_000L, null);
        finish(first, new RefundOutcome.Approved("rf_" + UUID.randomUUID(), 0));
        finish(second, new RefundOutcome.Declined("do_not_honor"));

        List<PaymentIntentEvent> recorded = transactions.inTransaction(() -> events.history(id)).stream()
                .map(event -> event.event()).toList();
        assertEquals(List.of(new PaymentIntentEvent.RefundReserved(first.refundId(), 6_000),
                new PaymentIntentEvent.RefundReserved(second.refundId(), 4_000),
                new PaymentIntentEvent.RefundSucceeded(first.refundId()),
                new PaymentIntentEvent.RefundReleased(second.refundId())), recorded.subList(3, recorded.size()));
    }

    @Test
    void theSecondOfTwoWritersHasToRepeatItsTransaction() {
        String id = created();
        PaymentIntentAggregate outdated = transactions.inTransaction(() -> events.load(id));
        intents.cancel(merchant.merchantId(), id, null);

        assertThrows(ConcurrencyConflictException.class, () -> transactions.inTransaction(() -> events.append(
                outdated, new PaymentIntentEvent.Confirmed("visa", "4242", 12, 2099), clock.instant())));
        assertEquals(List.of("created", "canceled"), types(id));
    }

    /** Refunds, a dispute and the settlement of one payment, all at once. */
    @RepeatedTest(10)
    void noEventIsLostInARace() throws Exception {
        String id = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        String entry = intents.require(merchant.merchantId(), id).captureEntryId();
        List<Refunds.RefundPreparation> open = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            open.add(refunds.prepare(merchant.merchantId(), id, 1_000L, null));
        }
        List<Callable<Object>> writers = new ArrayList<>();
        for (Refunds.RefundPreparation refund : open) {
            RefundOutcome answer = writers.size() % 2 == 0
                    ? new RefundOutcome.Approved("rf_" + UUID.randomUUID(), 0)
                    : new RefundOutcome.Declined("do_not_honor");
            writers.add(() -> finish(refund, answer));
        }
        writers.add(() -> ledgers.inRetryingTransaction(() -> intents.recordSettled(id, entry)));
        writers.add(() -> {
            dispute(id, "dispute.opened", "dp_" + UUID.randomUUID());
            return null;
        });
        CyclicBarrier start = new CyclicBarrier(writers.size());
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> results = new ArrayList<>();
            for (Callable<Object> writer : writers) {
                results.add(threads.submit(() -> {
                    start.await();
                    return writer.call();
                }));
            }
            for (Future<Object> result : results) {
                result.get();
            }
        }

        List<String> recorded = types(id);
        assertEquals(List.of("created", "confirmed", "charge_approved", "refund_reserved", "refund_reserved",
                "refund_reserved", "refund_reserved"), recorded.subList(0, 7));
        assertEquals(List.of("dispute_opened", "refund_released", "refund_released", "refund_succeeded",
                "refund_succeeded", "settled"), recorded.subList(7, recorded.size()).stream().sorted().toList());
        PaymentIntent payment = intents.require(merchant.merchantId(), id);
        assertEquals(PiState.DISPUTED, payment.state());
        assertEquals("partially_refunded", payment.statusBeforeDispute());
        assertEquals(2_000, payment.amountRefundedMinor());
    }

    /** An older version that is still running during a release writes the row only. */
    @Test
    void aChangeWithoutAnEventIsRecordedBeforeTheNextOne() {
        String id = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID, PAYMENT_INTENTS.CAPTURE_ENTRY_ID)
                .where(PAYMENT_INTENTS.ID.eq(id))
                .execute();

        dispute(id, "dispute.opened", "dp_" + UUID.randomUUID());

        assertEquals(List.of("created", "confirmed", "charge_approved", "imported", "dispute_opened"), types(id));
    }

    @Test
    void aPaymentWithoutAnyEventGetsItsHistoryWithItsNextChange() {
        String id = "pi_" + UUID.randomUUID();
        dsl.insertInto(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.ID, id)
                .set(PAYMENT_INTENTS.MERCHANT_ID, merchant.merchantId().value())
                .set(PAYMENT_INTENTS.AMOUNT_MINOR, 500L)
                .set(PAYMENT_INTENTS.CURRENCY, "CAD")
                .set(PAYMENT_INTENTS.STATUS, "requires_payment_method")
                .execute();

        intents.cancel(merchant.merchantId(), id, null);

        assertEquals(List.of("created", "imported", "canceled"), types(id));
    }

    private String created() {
        return intents.create(merchant.merchantId(), 10_000, CurrencyCode.CAD, "events", Map.of("order", "7")).id();
    }

    private Refund finish(Refunds.RefundPreparation refund, RefundOutcome outcome) {
        return ledgers.inRetryingTransaction(() -> refunds.finish(refund, new Refunds.RefundCall(outcome, 5)));
    }

    private void dispute(String id, String type, String reference) {
        ProcessorEvent event = new ProcessorEvent("evt_" + UUID.randomUUID(), type, clock.instant(),
                Map.of("object_id", id, "processor_ref", reference, "amount_minor", 10_000L, "currency", "CAD"));
        ledgers.inRetryingTransaction(() -> {
            disputes.apply(event);
            return null;
        });
    }

    private List<String> types(String id) {
        return transactions.inTransaction(() -> events.history(id)).stream()
                .map(event -> PaymentEventJson.type(event.event()))
                .toList();
    }
}
