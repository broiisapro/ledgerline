package dev.ledgerline.api.recon;

import static dev.ledgerline.db.jooq.Tables.DISPUTES;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYOUTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.sim.ProcessorEngine;
import java.time.Instant;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.context.ApplicationContext;

/**
 * Builds the ledger side of a settlement file with plain fixtures (FR-1.24's tests): a merchant and
 * its chart of accounts, a payment intent with its PENDING capture entry, a refund with its PENDING
 * entry, a paid payout and a dispute with their entries, plus the {@code processor_attempts} rows
 * the records match by. The charges themselves are made on the simulator engine directly, so the
 * expected settlement file is the simulator's own and the tests do not depend on the payments
 * endpoints (which arrive in issue #87).
 */
public final class ReconciliationFixtures {

    public static final String CAPTURE_DESCRIPTION = "fixture capture";

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final ReconTestProcessorClient processor;
    private final AuthTestSupport auth;

    private ReconciliationFixtures(DSLContext dsl, IdGenerator ids, MerchantLedgers ledgers,
            LedgerAccounts accounts, ReconTestProcessorClient processor, AuthTestSupport auth) {
        this.dsl = dsl;
        this.ids = ids;
        this.ledgers = ledgers;
        this.accounts = accounts;
        this.processor = processor;
        this.auth = auth;
    }

    public static ReconciliationFixtures from(ApplicationContext context) {
        return new ReconciliationFixtures(context.getBean(DSLContext.class), context.getBean(IdGenerator.class),
                context.getBean(MerchantLedgers.class), context.getBean(LedgerAccounts.class),
                context.getBean(ReconTestProcessorClient.class), AuthTestSupport.from(context));
    }

    /** A merchant with the chart of accounts a charge needs. */
    public AuthTestSupport.NewMerchant merchant(CurrencyCode... currencies) {
        return currencies.length == 0 ? auth.newMerchant() : auth.newMerchant(currencies);
    }

    /** An approved charge with its PENDING capture entry and its approved attempt row. */
    public Charge charge(AuthTestSupport.NewMerchant merchant, long amountMinor, CurrencyCode currency,
                         long platformFeeMinor, Instant occurredAt) {
        return charge(merchant, ids.next("pi"), amountMinor, currency, platformFeeMinor, occurredAt);
    }

    /**
     * The same charge under a caller-chosen payment intent id. Processor references are derived from
     * the idempotency key, so a fixed id makes the simulator's deterministic corruption decisions
     * reproducible; tests that assert an exact break shape use this.
     */
    public Charge charge(AuthTestSupport.NewMerchant merchant, String paymentIntentId, long amountMinor,
                         CurrencyCode currency, long platformFeeMinor, Instant occurredAt) {
        MerchantId merchantId = merchant.merchantId();
        String processorKey = paymentIntentId + ":attempt_1";
        ProcessorEngine.Result result = processor.engine().charge(new ProcessorEngine.ChargeRequest(
                processorKey, amountMinor, currency, "pm_test_visa", paymentIntentId,
                merchantId.value(), CAPTURE_DESCRIPTION));
        if (result.outcome() != ProcessorEngine.Outcome.APPROVED) {
            throw new IllegalStateException("the fixture charge was not approved: " + result.outcome());
        }
        String captureEntryId = postCapture(merchantId, currency, amountMinor, platformFeeMinor);
        dsl.insertInto(PAYMENT_INTENTS)
                .columns(PAYMENT_INTENTS.ID, PAYMENT_INTENTS.MERCHANT_ID, PAYMENT_INTENTS.AMOUNT_MINOR,
                        PAYMENT_INTENTS.CURRENCY, PAYMENT_INTENTS.STATUS, PAYMENT_INTENTS.DESCRIPTION,
                        PAYMENT_INTENTS.PROCESSOR_OUTCOME, PAYMENT_INTENTS.FEE_MINOR,
                        PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR, PAYMENT_INTENTS.CAPTURE_ENTRY_ID,
                        PAYMENT_INTENTS.CREATED_AT, PAYMENT_INTENTS.UPDATED_AT)
                .values(paymentIntentId, merchantId.value(), amountMinor, currency.name(), "succeeded",
                        CAPTURE_DESCRIPTION, "approved", platformFeeMinor, amountMinor, captureEntryId,
                        ReconciliationRepository.offsetDateTime(occurredAt),
                        ReconciliationRepository.offsetDateTime(occurredAt))
                .execute();
        dsl.insertInto(PROCESSOR_ATTEMPTS)
                .columns(PROCESSOR_ATTEMPTS.ID, PROCESSOR_ATTEMPTS.OBJECT_TYPE, PROCESSOR_ATTEMPTS.OBJECT_ID,
                        PROCESSOR_ATTEMPTS.KIND, PROCESSOR_ATTEMPTS.ATTEMPT_NO,
                        PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY, PROCESSOR_ATTEMPTS.OUTCOME,
                        PROCESSOR_ATTEMPTS.PROCESSOR_REF, PROCESSOR_ATTEMPTS.PROCESSOR_FEE_MINOR,
                        PROCESSOR_ATTEMPTS.LATENCY_MS, PROCESSOR_ATTEMPTS.CREATED_AT,
                        PROCESSOR_ATTEMPTS.COMPLETED_AT)
                .values(ids.next("pat"), "payment_intent", paymentIntentId, "charge", 1, processorKey,
                        "approved", result.processorRef(), result.processorFeeMinor(), 1,
                        ReconciliationRepository.offsetDateTime(occurredAt),
                        ReconciliationRepository.offsetDateTime(occurredAt))
                .execute();
        return new Charge(paymentIntentId, merchantId.value(), processorKey, result.processorRef(),
                amountMinor, currency, platformFeeMinor, captureEntryId, occurredAt);
    }

    /** A succeeded partial refund with its PENDING entry; the intent's refund counter moves too. */
    public Refund refund(Charge charge, long amountMinor, Instant occurredAt) {
        return refund(charge, ids.next("re"), amountMinor, occurredAt);
    }

    /** The same refund under a caller-chosen refund id, for reproducible corruption decisions. */
    public Refund refund(Charge charge, String refundId, long amountMinor, Instant occurredAt) {
        String processorKey = refundId + ":attempt_1";
        ProcessorEngine.Result result = processor.engine().refund(new ProcessorEngine.RefundRequest(
                processorKey, charge.processorRef(), amountMinor, charge.currency(), refundId, charge.merchantId()));
        if (result.outcome() != ProcessorEngine.Outcome.APPROVED) {
            throw new IllegalStateException("the fixture refund was not approved: " + result.outcome());
        }
        String entryId = postRefund(charge.merchantId(), charge.currency(), amountMinor);
        dsl.insertInto(REFUNDS)
                .columns(REFUNDS.ID, REFUNDS.MERCHANT_ID, REFUNDS.PAYMENT_INTENT_ID, REFUNDS.AMOUNT_MINOR,
                        REFUNDS.CURRENCY, REFUNDS.REASON, REFUNDS.STATUS, REFUNDS.PROCESSOR_REF,
                        REFUNDS.ENTRY_ID, REFUNDS.CREATED_AT)
                .values(refundId, charge.merchantId(), charge.paymentIntentId(), amountMinor,
                        charge.currency().name(), "fixture refund", "succeeded", result.processorRef(),
                        entryId, ReconciliationRepository.offsetDateTime(occurredAt))
                .execute();
        dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR, PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR.plus(amountMinor))
                .set(PAYMENT_INTENTS.STATUS, DSL.case_()
                        .when(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR.plus(amountMinor)
                                        .eq(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR),
                                DSL.val("refunded"))
                        .else_(DSL.val("partially_refunded")))
                .where(PAYMENT_INTENTS.ID.eq(charge.paymentIntentId()))
                .execute();
        dsl.insertInto(PROCESSOR_ATTEMPTS)
                .columns(PROCESSOR_ATTEMPTS.ID, PROCESSOR_ATTEMPTS.OBJECT_TYPE, PROCESSOR_ATTEMPTS.OBJECT_ID,
                        PROCESSOR_ATTEMPTS.KIND, PROCESSOR_ATTEMPTS.ATTEMPT_NO,
                        PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY, PROCESSOR_ATTEMPTS.OUTCOME,
                        PROCESSOR_ATTEMPTS.PROCESSOR_REF, PROCESSOR_ATTEMPTS.PROCESSOR_FEE_MINOR,
                        PROCESSOR_ATTEMPTS.LATENCY_MS, PROCESSOR_ATTEMPTS.CREATED_AT,
                        PROCESSOR_ATTEMPTS.COMPLETED_AT)
                .values(ids.next("pat"), "refund", refundId, "refund", 1, processorKey, "approved",
                        result.processorRef(), result.processorFeeMinor(), 1,
                        ReconciliationRepository.offsetDateTime(occurredAt),
                        ReconciliationRepository.offsetDateTime(occurredAt))
                .execute();
        return new Refund(refundId, charge.merchantId(), charge.paymentIntentId(), processorKey,
                result.processorRef(), amountMinor, charge.currency(), entryId, occurredAt);
    }

    /** A paid payout with its POSTED entry (K31: Dr merchant_balance / Cr payout_clearing). */
    public Payout payout(AuthTestSupport.NewMerchant merchant, long amountMinor, CurrencyCode currency,
                         Instant occurredAt) {
        return payout(merchant, amountMinor, currency, occurredAt, occurredAt);
    }

    /**
     * A paid payout whose rail resolution and application instants differ, mirroring the event
     * consumer's two writes (decision K47): {@code paid_at} is the rail's resolution instant carried
     * by {@code payout.paid}, {@code updated_at} is when the event was applied. A null resolution
     * instant stands for a row the event never stamped, which falls back to {@code updated_at}.
     */
    public Payout payout(AuthTestSupport.NewMerchant merchant, long amountMinor, CurrencyCode currency,
                         Instant resolvedAt, Instant appliedAt) {
        MerchantId merchantId = merchant.merchantId();
        String payoutId = ids.next("po");
        String processorKey = payoutId + ":attempt_1";
        ProcessorEngine.Result result = processor.engine().payout(new ProcessorEngine.PayoutRequest(
                processorKey, amountMinor, currency, "bank_test_destination", payoutId, merchantId.value()));
        if (result.outcome() != ProcessorEngine.Outcome.PENDING && result.outcome() != ProcessorEngine.Outcome.APPROVED) {
            throw new IllegalStateException("the fixture payout was not accepted: " + result.outcome());
        }
        String entryId = postPayout(merchantId, currency, amountMinor);
        Instant submittedAt = (resolvedAt == null ? appliedAt : resolvedAt).minusSeconds(60);
        dsl.insertInto(PAYOUTS)
                .columns(PAYOUTS.ID, PAYOUTS.MERCHANT_ID, PAYOUTS.CURRENCY, PAYOUTS.AMOUNT_MINOR,
                        PAYOUTS.PAYOUT_DATE, PAYOUTS.STATUS, PAYOUTS.PROCESSOR_REF, PAYOUTS.PAID_AT,
                        PAYOUTS.ENTRY_ID, PAYOUTS.CREATED_AT, PAYOUTS.UPDATED_AT)
                .values(payoutId, merchantId.value(), currency.name(), amountMinor,
                        java.time.LocalDate.ofInstant(submittedAt, java.time.ZoneOffset.UTC), "paid",
                        result.processorRef(),
                        resolvedAt == null ? null : ReconciliationRepository.offsetDateTime(resolvedAt),
                        entryId, ReconciliationRepository.offsetDateTime(submittedAt),
                        ReconciliationRepository.offsetDateTime(appliedAt))
                .execute();
        dsl.insertInto(PROCESSOR_ATTEMPTS)
                .columns(PROCESSOR_ATTEMPTS.ID, PROCESSOR_ATTEMPTS.OBJECT_TYPE, PROCESSOR_ATTEMPTS.OBJECT_ID,
                        PROCESSOR_ATTEMPTS.KIND, PROCESSOR_ATTEMPTS.ATTEMPT_NO,
                        PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY, PROCESSOR_ATTEMPTS.OUTCOME,
                        PROCESSOR_ATTEMPTS.PROCESSOR_REF, PROCESSOR_ATTEMPTS.PROCESSOR_FEE_MINOR,
                        PROCESSOR_ATTEMPTS.LATENCY_MS, PROCESSOR_ATTEMPTS.CREATED_AT,
                        PROCESSOR_ATTEMPTS.COMPLETED_AT)
                .values(ids.next("pat"), "payout", payoutId, "payout", 1, processorKey, "approved",
                        result.processorRef(), result.processorFeeMinor(), 1,
                        ReconciliationRepository.offsetDateTime(submittedAt),
                        ReconciliationRepository.offsetDateTime(submittedAt))
                .execute();
        return new Payout(payoutId, merchantId.value(), processorKey, result.processorRef(), amountMinor,
                currency, entryId, resolvedAt == null ? appliedAt : resolvedAt);
    }

    /** An opened (and optionally won) dispute with its POSTED entries, per K31. */
    public Dispute dispute(Charge charge, long amountMinor, long processorFeeMinor, boolean won,
                           Instant openedAt, Instant resolvedAt) {
        String disputeId = ids.next("dp");
        String processorRef = "dp_" + disputeId.substring(3, 15);
        String openedEntryId = postDisputeOpened(charge.merchantId(), charge.currency(), amountMinor,
                processorFeeMinor);
        String resolutionEntryId = null;
        if (won) {
            resolutionEntryId = postDisputeReversal(charge.merchantId(), charge.currency(), amountMinor);
        }
        dsl.insertInto(DISPUTES)
                .columns(DISPUTES.ID, DISPUTES.MERCHANT_ID, DISPUTES.PAYMENT_INTENT_ID,
                        DISPUTES.PROCESSOR_DISPUTE_REF, DISPUTES.AMOUNT_MINOR, DISPUTES.FEE_MINOR,
                        DISPUTES.CURRENCY, DISPUTES.STATUS, DISPUTES.OPENED_ENTRY_ID,
                        DISPUTES.RESOLUTION_ENTRY_ID, DISPUTES.OPENED_AT, DISPUTES.RESOLVED_AT)
                .values(disputeId, charge.merchantId(), charge.paymentIntentId(), processorRef, amountMinor,
                        processorFeeMinor, charge.currency().name(), won ? "won" : "opened", openedEntryId,
                        resolutionEntryId, ReconciliationRepository.offsetDateTime(openedAt),
                        resolvedAt == null ? null : ReconciliationRepository.offsetDateTime(resolvedAt))
                .execute();
        return new Dispute(disputeId, charge.merchantId(), charge.paymentIntentId(), processorRef,
                amountMinor, processorFeeMinor, charge.currency(), won, openedEntryId, resolutionEntryId,
                openedAt, resolvedAt);
    }

    private String postCapture(MerchantId merchant, CurrencyCode currency, long grossMinor, long feeMinor) {
        Account receivable = account(merchant, "processor_receivable", currency);
        Account balance = account(merchant, "merchant_balance", currency);
        Account feeRevenue = account(merchant, "fee_revenue", currency);
        long netMinor = Math.subtractExact(grossMinor, feeMinor);
        return posted(ledgers.forMerchant(merchant).post(new EntryRequest(EntryType.PAYMENT_CAPTURE,
                CAPTURE_DESCRIPTION, List.of(
                        new PostingRequest(receivable.id(), grossMinor, currency, Layer.PENDING),
                        new PostingRequest(balance.id(), Math.negateExact(netMinor), currency, Layer.PENDING),
                        new PostingRequest(feeRevenue.id(), Math.negateExact(feeMinor), currency, Layer.PENDING)))));
    }

    private String postRefund(String merchantId, CurrencyCode currency, long amountMinor) {
        MerchantId merchant = new MerchantId(merchantId);
        Account balance = account(merchant, "merchant_balance", currency);
        Account receivable = account(merchant, "processor_receivable", currency);
        return posted(ledgers.forMerchant(merchant).post(new EntryRequest(EntryType.REFUND, "fixture refund",
                List.of(
                        new PostingRequest(balance.id(), amountMinor, currency, Layer.PENDING),
                        new PostingRequest(receivable.id(), Math.negateExact(amountMinor), currency, Layer.PENDING)))));
    }

    private String postPayout(MerchantId merchant, CurrencyCode currency, long amountMinor) {
        Account balance = account(merchant, "merchant_balance", currency);
        Account clearing = account(merchant, "payout_clearing", currency);
        // the fixture pays out funds an earlier settlement already made available, so the FR-1.6
        // guard on the un-settled pending balance is deliberately not applied
        return posted(ledgers.engineForMerchant(merchant).postWithoutFundsGuard(new EntryRequest(
                EntryType.PAYOUT, "fixture payout", List.of(
                        new PostingRequest(balance.id(), amountMinor, currency, Layer.POSTED),
                        new PostingRequest(clearing.id(), Math.negateExact(amountMinor), currency, Layer.POSTED)))));
    }

    private String postDisputeOpened(String merchantId, CurrencyCode currency, long amountMinor,
                                     long processorFeeMinor) {
        MerchantId merchant = new MerchantId(merchantId);
        Account balance = account(merchant, "merchant_balance", currency);
        Account receivable = account(merchant, "processor_receivable", currency);
        Account feeRevenue = account(merchant, "fee_revenue", currency);
        return posted(ledgers.forMerchant(merchant).post(new EntryRequest(EntryType.DISPUTE_DEBIT,
                "fixture dispute", List.of(
                        new PostingRequest(balance.id(), Math.addExact(amountMinor, processorFeeMinor), currency,
                                Layer.POSTED),
                        new PostingRequest(receivable.id(), Math.negateExact(amountMinor), currency, Layer.POSTED),
                        new PostingRequest(feeRevenue.id(), Math.negateExact(processorFeeMinor), currency,
                                Layer.POSTED)))));
    }

    private String postDisputeReversal(String merchantId, CurrencyCode currency, long amountMinor) {
        MerchantId merchant = new MerchantId(merchantId);
        Account balance = account(merchant, "merchant_balance", currency);
        Account receivable = account(merchant, "processor_receivable", currency);
        return posted(ledgers.engineForMerchant(merchant).postWithoutFundsGuard(new EntryRequest(
                EntryType.DISPUTE_REVERSAL, "fixture dispute reversal", List.of(
                        new PostingRequest(receivable.id(), amountMinor, currency, Layer.POSTED),
                        new PostingRequest(balance.id(), Math.negateExact(amountMinor), currency, Layer.POSTED)))));
    }

    /** The id of one chart-of-accounts account, for balance assertions. */
    public String accountId(MerchantId merchant, String code, CurrencyCode currency) {
        return account(merchant, code, currency).id().value();
    }

    private Account account(MerchantId merchant, String code, CurrencyCode currency) {
        return accounts.findByCode(merchant, code, currency)
                .orElseThrow(() -> new IllegalStateException("fixture account missing: " + code + " " + currency));
    }

    private static String posted(PostResult result) {
        if (result instanceof PostResult.Posted posted) {
            return posted.entry().id().value();
        }
        PostResult.Rejected rejected = (PostResult.Rejected) result;
        throw new IllegalStateException("the fixture entry was rejected: " + rejected.code() + " " + rejected.detail());
    }

    /** A hand-built settlement file for exact-record tests; the SHA-256 is arbitrary. */
    public static ProcessorClient.SettlementFile file(java.time.LocalDate date,
            ProcessorClient.SettlementRecord... records) {
        return new ProcessorClient.SettlementFile(date, "scripted-" + date,
                List.of(records));
    }

    /** One CSV row, with {@code net = gross - fee} computed the way the simulator computes it. */
    public static ProcessorClient.SettlementRecord record(String recordType, String processorRef,
            String idempotencyKey, String objectId, CurrencyCode currency, long grossMinor, long feeMinor,
            Instant occurredAt) {
        return new ProcessorClient.SettlementRecord(recordType, processorRef, idempotencyKey, objectId, null,
                currency, grossMinor, feeMinor, Math.subtractExact(grossMinor, feeMinor), occurredAt);
    }

    public record Charge(String paymentIntentId, String merchantId, String processorKey, String processorRef,
                         long amountMinor, CurrencyCode currency, long platformFeeMinor, String captureEntryId,
                         Instant occurredAt) {
    }

    public record Refund(String refundId, String merchantId, String paymentIntentId, String processorKey,
                         String processorRef, long amountMinor, CurrencyCode currency, String entryId,
                         Instant occurredAt) {
    }

    public record Payout(String payoutId, String merchantId, String processorKey, String processorRef,
                         long amountMinor, CurrencyCode currency, String entryId, Instant occurredAt) {
    }

    public record Dispute(String disputeId, String merchantId, String paymentIntentId, String processorRef,
                          long amountMinor, long processorFeeMinor, CurrencyCode currency, boolean won,
                          String openedEntryId, String resolutionEntryId, Instant openedAt, Instant resolvedAt) {
    }
}
