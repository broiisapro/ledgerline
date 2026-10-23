package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/**
 * FR-1.15's two invariants under stress: a refund <em>debits</em> the merchant (Dr
 * {@code merchant_balance} / Cr {@code processor_receivable} in the PENDING layer, decision K31),
 * and no sequence of partial refunds — random, or raced from two threads — can ever exceed the
 * captured amount. The concurrent case is the classic bug: without the versioned reservation in
 * {@code Refunds.prepare}, both threads pass the limit check and the cumulative refunded amount
 * walks past the capture.
 */
class RefundSignAndLimitTest extends RefundTestBase {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private org.jooq.DSLContext dsl;

    @Test
    void theRefundDebitsTheMerchantAndRandomPartialSequencesNeverExceedCaptured() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        long captured = 10_000;
        String intentId = confirmedIntent(merchant, captured, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        Account balance = requireAccount(merchant, "merchant_balance", CurrencyCode.CAD);
        Account receivable = requireAccount(merchant, "processor_receivable", CurrencyCode.CAD);

        Random random = new Random(97);
        long refunded = 0;
        int partials = 0;
        while (refunded < captured) {
            long remaining = captured - refunded;
            if (remaining >= 2) {
                // an over-request is rejected and must not move the cumulative refunded amount
                long over = remaining + 1 + random.nextInt(1000);
                PaymentException rejected = assertThrows(PaymentException.class,
                        () -> refunds.create(merchant.merchantId(), intentId, over, "requested_by_customer"));
                assertEquals(PaymentException.Kind.REFUND_EXCEEDS_CAPTURED, rejected.kind());
                assertEquals(refunded, intents.require(merchant.merchantId(), intentId).amountRefundedMinor(),
                        "a rejected refund must not reserve anything");
            }
            long amount = 1 + random.nextInt((int) Math.min(remaining, 2500));
            Refund refund = refunds.create(merchant.merchantId(), intentId, amount, "requested_by_customer");
            assertEquals("succeeded", refund.status(), "the processor approved the refund (K38)");
            assertNotNull(refund.processorRef());
            partials++;
            refunded += amount;
            assertEquals(refunded, intents.require(merchant.merchantId(), intentId).amountRefundedMinor());

            JournalEntry entry = requireEntry(merchant, refund.entryId());
            assertEquals(EntryType.REFUND, entry.type());
            assertEquals(amount, postingSum(entry, balance),
                    "the refund debits the merchant balance: the posting is positive");
            assertEquals(-amount, postingSum(entry, receivable),
                    "the refund credits processor_receivable");
            assertTrue(entry.postings().stream().allMatch(posting -> posting.layer() == Layer.PENDING));
        }

        assertEquals(partials, refundRowCount(intentId));
        assertEquals("refunded", intents.require(merchant.merchantId(), intentId).state().wireName());
        // the terminal state rejects one more refund before the limit even matters
        PaymentException terminal = assertThrows(PaymentException.class,
                () -> refunds.create(merchant.merchantId(), intentId, 1L, "requested_by_customer"));
        assertEquals(PaymentException.Kind.INVALID_STATE_TRANSITION, terminal.kind());
    }

    @Test
    void concurrentRefundsCannotExceedTheCapturedAmount() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier startTogether = new CyclicBarrier(2);
            Callable<Object> sixThousand = () -> {
                startTogether.await(10, TimeUnit.SECONDS);
                try {
                    return refunds.create(merchant.merchantId(), intentId, 6000L, "requested_by_customer");
                } catch (PaymentException rejected) {
                    return rejected;
                }
            };
            Future<Object> first = pool.submit(sixThousand);
            Future<Object> second = pool.submit(sixThousand);
            List<Object> results = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));

            assertEquals(1, results.stream().filter(Refund.class::isInstance).count(),
                    "exactly one of two racing 6000 refunds may exist: " + results);
            PaymentException rejected = results.stream()
                    .filter(PaymentException.class::isInstance)
                    .map(PaymentException.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("the loser must be rejected: " + results));
            assertEquals(PaymentException.Kind.REFUND_EXCEEDS_CAPTURED, rejected.kind());
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(6000, intents.require(merchant.merchantId(), intentId).amountRefundedMinor());
        assertEquals(1, refundRowCount(intentId), "the loser reserved nothing and left no refund row");
        assertEquals("partially_refunded", intents.require(merchant.merchantId(), intentId).state().wireName());

        // the remaining 4000 is still refundable
        Refund rest = refunds.create(merchant.merchantId(), intentId, null, "requested_by_customer");
        assertEquals(4000, rest.amountMinor());
        assertEquals("refunded", intents.require(merchant.merchantId(), intentId).state().wireName());
    }

    private int refundRowCount(String intentId) {
        return dsl.fetchCount(dev.ledgerline.db.jooq.Tables.REFUNDS,
                dev.ledgerline.db.jooq.Tables.REFUNDS.PAYMENT_INTENT_ID.eq(intentId));
    }
}
