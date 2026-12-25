package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.disputes.DisputeEventListener;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.ProcessorClient.RefundOutcome;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A refund takes a while at the processor, and the payment can change in the meantime: another
 * refund finishes, or the customer opens a dispute. Once the processor has paid the money back, the
 * refund and its ledger entry must be recorded whatever the payment looks like by then.
 */
@AutoConfigureMockMvc
class RefundsInFlightIT extends RefundTestBase {

    private static final RefundOutcome DECLINED = new RefundOutcome.Declined("do_not_honor");

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private DisputeEventListener disputes;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    private AuthTestSupport.NewMerchant merchant;
    private String intentId;

    @BeforeEach
    void aConfirmedPayment() throws Exception {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
    }

    @Test
    void twoRefundsThatUseUpThePaymentAreBothRecorded() {
        Refunds.RefundPreparation first = prepare(6_000);
        Refunds.RefundPreparation second = prepare(4_000);

        assertRecorded(finish(first, approved()));
        assertEquals(PiState.PARTIALLY_REFUNDED, intent().state(), "the other refund could still be declined");
        assertRecorded(finish(second, approved()));

        assertEquals(PiState.REFUNDED, intent().state());
        assertEquals(10_000, intent().amountRefundedMinor());
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    @Test
    void theAmountOfADeclinedRefundCanBeRefundedAgain() {
        Refunds.RefundPreparation first = prepare(6_000);
        Refunds.RefundPreparation second = prepare(4_000);

        finish(first, approved());
        assertEquals("failed", finish(second, DECLINED).status());
        assertEquals(PiState.PARTIALLY_REFUNDED, intent().state());

        assertRecorded(finish(prepare(4_000), approved()));
        assertEquals(PiState.REFUNDED, intent().state());
    }

    @Test
    void refundsThatFinishAtTheSameTimeEndInAFullRefund() throws Exception {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 15; round++) {
                intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
                Refunds.RefundPreparation first = prepare(6_000);
                Refunds.RefundPreparation second = prepare(4_000);
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Refund> one = threads.submit(() -> {
                    start.await();
                    return finish(first, approved());
                });
                Future<Refund> two = threads.submit(() -> {
                    start.await();
                    return finish(second, approved());
                });
                assertRecorded(one.get());
                assertRecorded(two.get());
                assertEquals(PiState.REFUNDED, intent().state(), "round " + round);
            }
        }
    }

    @Test
    void aRefundApprovedDuringADisputeIsRecordedAndTheDisputeStaysOpen() {
        Refunds.RefundPreparation refund = prepare(2_500);
        String dispute = openDispute();

        assertRecorded(finish(refund, approved()));
        assertEquals(PiState.DISPUTED, intent().state());

        resolve(dispute, "dispute.won");
        assertEquals(PiState.PARTIALLY_REFUNDED, intent().state());
        assertEquals(7_500, intent().refundableMinor());
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    @Test
    void aPaymentRefundedInFullDuringADisputeIsRefundedOnceTheDisputeIsWon() {
        Refunds.RefundPreparation refund = prepare(10_000);
        String dispute = openDispute();
        assertRecorded(finish(refund, approved()));

        resolve(dispute, "dispute.won");
        assertEquals(PiState.REFUNDED, intent().state());
    }

    @Test
    void aRefundApprovedAfterALostDisputeIsStillRecorded() {
        Refunds.RefundPreparation refund = prepare(2_500);
        resolve(openDispute(), "dispute.lost");

        assertRecorded(finish(refund, approved()));
        assertEquals(PiState.DISPUTE_LOST, intent().state());
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    private static RefundOutcome approved() {
        return new RefundOutcome.Approved("rf_" + UUID.randomUUID(), 0);
    }

    private Refunds.RefundPreparation prepare(long amountMinor) {
        return refunds.prepare(merchant.merchantId(), intentId, amountMinor, null);
    }

    private Refund finish(Refunds.RefundPreparation preparation, RefundOutcome outcome) {
        return ledgers.inRetryingTransaction(() -> refunds.finish(preparation, new Refunds.RefundCall(outcome, 5)));
    }

    private void assertRecorded(Refund refund) {
        Refund stored = refunds.require(merchant.merchantId(), refund.id());
        assertAll(
                () -> assertEquals("succeeded", stored.status()),
                () -> assertNotNull(stored.entryId(), "the ledger must know about the money"));
    }

    private PaymentIntent intent() {
        return intents.require(merchant.merchantId(), intentId);
    }

    private String openDispute() {
        String reference = "dp_" + UUID.randomUUID();
        apply("dispute.opened", reference);
        return reference;
    }

    private void resolve(String reference, String type) {
        apply(type, reference);
    }

    private void apply(String type, String reference) {
        ProcessorEvent event = new ProcessorEvent("evt_" + UUID.randomUUID(), type, clock.instant(),
                Map.of("object_id", intentId, "processor_ref", reference, "amount_minor", 10_000L, "currency", "CAD"));
        transactions.inTransaction(() -> disputes.apply(event));
    }
}
