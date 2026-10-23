package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Refunds (FR-1.15), the managed-idempotency flow of decision K12: {@link #prepare} validates the
 * state, the cumulative limit and the funds guard and <em>reserves</em> the amount under the
 * intent's optimistic version — so two concurrent refunds can never both pass the limit check —
 * then writes the refund row (status {@code pending}) and its processor attempt in the same
 * transaction, publishing {@code refund.created} with that pending object; {@link #submit} calls
 * the processor outside any transaction with the deterministic key
 * {@code <re_id>:attempt_<n>}; {@link #finish} posts the PENDING refund entry (Dr
 * {@code merchant_balance} / Cr {@code processor_receivable}, decision K31), moves the intent to
 * {@code partially_refunded} or {@code refunded}, moves the refund to {@code succeeded} and
 * publishes {@code refund.succeeded} — one transaction the caller also stores the idempotency
 * response in.
 *
 * <p>A declined processor refund releases the reservation and marks the refund {@code failed} with
 * its {@code failure_code}; the contract has no {@code refund.failed} event type, so the decline
 * updates the row and the {@code refund.created} event that already went out stands. An unknown
 * outcome keeps the reservation (conservative: the refund may exist at the rail) and leaves the
 * refund {@code pending}; the frozen {@code ProcessorClient.lookup} answers charges only, so Phase 1
 * does not auto-resolve unknown refunds — a documented gap. Reconciliation only moves the refund's
 * entry from PENDING to POSTED; it never changes the status (decision K38).
 */
@Component
public class Refunds {

    private static final String MERCHANT_BALANCE = "merchant_balance";
    private static final String PROCESSOR_RECEIVABLE = "processor_receivable";
    private static final String DEFAULT_REASON = "requested_by_customer";
    private static final Set<String> REASONS =
            Set.of("requested_by_customer", "duplicate", "fraudulent", "other");
    private static final DateTimeFormatter RFC_3339 = DateTimeFormatter.ISO_INSTANT;

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final PaymentIntents intents;
    private final ProcessorAttempts attempts;
    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final ProcessorClient processor;
    private final EventPublisher publisher;
    private final PaymentsProperties properties;

    public Refunds(DSLContext dsl, IdGenerator ids, Clock clock, PaymentIntents intents,
            ProcessorAttempts attempts, MerchantLedgers ledgers, LedgerAccounts accounts,
            ProcessorClient processor, EventPublisher publisher, PaymentsProperties properties) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.attempts = Objects.requireNonNull(attempts, "attempts");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.processor = Objects.requireNonNull(processor, "processor");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    /**
     * The whole flow in one call, for non-HTTP callers (tests, internal jobs): prepare, processor,
     * finish. The HTTP path drives the three steps itself so the idempotency response commits in
     * the final transaction (decision K12).
     */
    public Refund create(MerchantId merchant, String paymentIntentId, Long amountMinor, String reason) {
        RefundPreparation preparation = prepare(merchant, paymentIntentId, amountMinor, reason);
        RefundCall call = submit(preparation);
        return ledgers.inRetryingTransaction(() -> finish(preparation, call));
    }

    /** Transaction one: validate, reserve the amount under the intent's version, open the attempt. */
    public RefundPreparation prepare(MerchantId merchant, String paymentIntentId, Long amountMinor, String reason) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(paymentIntentId, "paymentIntentId");
        return ledgers.inRetryingTransaction(() -> prepareOnce(merchant, paymentIntentId, amountMinor, reason));
    }

    private RefundPreparation prepareOnce(MerchantId merchant, String paymentIntentId, Long amountMinor,
            String reason) {
        PaymentIntent intent = intents.require(merchant, paymentIntentId);
        if (intent.state() != PiState.SUCCEEDED && intent.state() != PiState.PARTIALLY_REFUNDED) {
            throw PaymentException.invalidStateTransition(intent.state(),
                    PaymentIntentStateMachine.allowedActions(intent.state()));
        }
        long remaining = intent.refundableMinor();
        long requested = amountMinor == null ? remaining : amountMinor;
        if (requested < 1) {
            throw PaymentException.invalidRequest("amount_minor must be positive");
        }
        if (requested > remaining) {
            throw PaymentException.refundExceedsCaptured(requested, paymentIntentId, intent.amountCapturedMinor(),
                    intent.amountRefundedMinor());
        }
        Account balance = account(merchant, MERCHANT_BALANCE, intent.currency());
        Balances balances = ledgers.forMerchant(merchant).balances(balance.id());
        if (balances.available() < requested) {
            throw PaymentException.insufficientFunds();
        }
        String refundReason = reason == null || reason.isBlank() ? DEFAULT_REASON : reason;
        if (!REASONS.contains(refundReason)) {
            throw PaymentException.invalidRequest("reason must be one of " + REASONS);
        }

        // The reservation is the limit check's concurrency control: the versioned increment can
        // only succeed while the intent's remaining amount still covers it, so two concurrent
        // refunds serialize here and the retry of the loser re-reads the reduced remaining.
        intents.reserveRefund(paymentIntentId, requested);

        String refundId = ids.next("re");
        Instant now = truncatedNow();
        dsl.insertInto(REFUNDS)
                .columns(REFUNDS.ID, REFUNDS.MERCHANT_ID, REFUNDS.PAYMENT_INTENT_ID, REFUNDS.AMOUNT_MINOR,
                        REFUNDS.CURRENCY, REFUNDS.REASON, REFUNDS.STATUS, REFUNDS.CREATED_AT)
                .values(refundId, merchant.value(), paymentIntentId, requested, intent.currency().name(),
                        refundReason, "pending", offsetDateTime(now))
                .execute();

        int attemptNo = attempts.nextAttemptNo("refund", refundId, "refund");
        String processorKey = refundId + ":attempt_" + attemptNo;
        String attemptId = attempts.insertPending("refund", refundId, "refund", attemptNo, processorKey);
        String chargeRef = intents.processorRef(paymentIntentId)
                .orElseThrow(() -> new IllegalStateException(
                        "succeeded intent " + paymentIntentId + " has no approved charge to refund"));
        Refund created = require(merchant, refundId);
        publisher.publish(new DomainEvent("refund.created", "refund", created.id(), merchant,
                canonicalObject(created), now));
        return new RefundPreparation(refundId, merchant, paymentIntentId, intent.currency(), requested, chargeRef,
                attemptId, processorKey);
    }

    /** The processor call: outside any transaction, with the refund's deterministic key. */
    public RefundCall submit(RefundPreparation preparation) {
        long startedAt = System.nanoTime();
        ProcessorClient.RefundOutcome outcome = processor.refund(preparation.chargeRef(), preparation.amountMinor(),
                preparation.currency(), preparation.processorKey());
        long elapsed = (System.nanoTime() - startedAt) / 1_000_000;
        return new RefundCall(outcome, (int) Math.min(Integer.MAX_VALUE, elapsed));
    }

    /**
     * Transaction two: post the entry, move the intent, publish and complete the attempt. Must run
     * inside the caller's transaction, which also stores the idempotency response.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Refund finish(RefundPreparation preparation, RefundCall call) {
        return switch (call.outcome()) {
            case ProcessorClient.RefundOutcome.Approved approved ->
                    completeApproved(preparation, approved.processorRef(), call.latencyMs());
            case ProcessorClient.RefundOutcome.Declined declined ->
                    completeDeclined(preparation, declined.declineCode(), call.latencyMs());
            case ProcessorClient.RefundOutcome.Unknown unknown ->
                    finishUnknown(preparation, unknown.errorClass(), call.latencyMs());
        };
    }

    private Refund completeApproved(RefundPreparation preparation, String processorRef, Integer latencyMs) {
        if (!attempts.claimCompletion(preparation.attemptId(), truncatedNow())) {
            return require(preparation.merchant(), preparation.refundId());
        }
        attempts.recordResolution(preparation.attemptId(), "approved", processorRef, null, null, latencyMs);

        Account balance = account(preparation.merchant(), MERCHANT_BALANCE, preparation.currency());
        Account receivable = account(preparation.merchant(), PROCESSOR_RECEIVABLE, preparation.currency());
        EntryRequest entry = new EntryRequest(EntryType.REFUND, "Refund of " + preparation.paymentIntentId(),
                List.of(
                        new PostingRequest(balance.id(), preparation.amountMinor(), preparation.currency(),
                                Layer.PENDING),
                        new PostingRequest(receivable.id(), -preparation.amountMinor(), preparation.currency(),
                                Layer.PENDING)),
                Optional.empty(),
                Map.of("payment_intent_id", preparation.paymentIntentId(), "refund_id", preparation.refundId()));
        JournalEntry posted = posted(ledgers.forMerchant(preparation.merchant()).post(entry));

        dsl.update(REFUNDS)
                .set(REFUNDS.PROCESSOR_REF, processorRef)
                .set(REFUNDS.ENTRY_ID, posted.id().value())
                .set(REFUNDS.STATUS, "succeeded")
                .where(REFUNDS.ID.eq(preparation.refundId()))
                .execute();

        PaymentIntent intent = intents.require(preparation.merchant(), preparation.paymentIntentId());
        PiAction action = intent.refundableMinor() == 0 ? PiAction.REFUND_FULL : PiAction.REFUND_PARTIAL;
        intents.transition(preparation.paymentIntentId(), action, "api",
                action == PiAction.REFUND_FULL ? "Refunded in full" : "Partially refunded");

        Refund refund = require(preparation.merchant(), preparation.refundId());
        publisher.publish(new DomainEvent("refund.succeeded", "refund", refund.id(), preparation.merchant(),
                canonicalObject(refund), truncatedNow()));
        return refund;
    }

    private Refund completeDeclined(RefundPreparation preparation, String declineCode, Integer latencyMs) {
        if (!attempts.claimCompletion(preparation.attemptId(), truncatedNow())) {
            return require(preparation.merchant(), preparation.refundId());
        }
        attempts.recordResolution(preparation.attemptId(), "declined", null, null, declineCode, latencyMs);
        // a declined refund never happened: take the reservation back so the amount is refundable again
        intents.releaseRefundReservation(preparation.paymentIntentId(), preparation.amountMinor());
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "failed")
                .set(REFUNDS.FAILURE_CODE, declineCode)
                .where(REFUNDS.ID.eq(preparation.refundId()))
                .execute();
        return require(preparation.merchant(), preparation.refundId());
    }

    private Refund finishUnknown(RefundPreparation preparation, String errorClass, int latencyMs) {
        Instant now = truncatedNow();
        attempts.recordUnknownIfOpen(preparation.attemptId(), latencyMs, errorClass,
                now.plus(properties.recovery().initialBackoff()));
        // conservative: the refund may exist at the rail, so the reservation stays until a human or
        // a later phase resolves it; the refund remains pending with its PENDING entry absent
        return require(preparation.merchant(), preparation.refundId());
    }

    /** One refund by id, scoped to the merchant. */
    public Optional<Refund> find(MerchantId merchant, String id) {
        Record row = dsl.selectFrom(REFUNDS)
                .where(REFUNDS.ID.eq(id).and(REFUNDS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        return row == null ? Optional.empty() : Optional.of(toRefund(row));
    }

    /** One refund or a {@code 404 not_found}. */
    public Refund require(MerchantId merchant, String id) {
        return find(merchant, id)
                .orElseThrow(() -> new NotFoundException("No refund " + id + " for this merchant."));
    }

    /** One page of the merchant's refunds, newest first, filtered by intent and status. */
    public Page<Refund> list(MerchantId merchant, Optional<String> paymentIntentId, Optional<String> status,
            Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = REFUNDS.MERCHANT_ID.eq(merchant.value());
        if (paymentIntentId.isPresent()) {
            condition = condition.and(REFUNDS.PAYMENT_INTENT_ID.eq(paymentIntentId.get()));
        }
        if (status.isPresent()) {
            condition = condition.and(REFUNDS.STATUS.eq(status.get()));
        }
        if (!cursor.isNone()) {
            Refund cursorRefund = find(merchant, cursor.value())
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(REFUNDS.CREATED_AT, REFUNDS.ID)
                    .lt(offsetDateTime(cursorRefund.createdAt()), cursorRefund.id()));
        }
        List<Record> rows = dsl.selectFrom(REFUNDS)
                .where(condition)
                .orderBy(REFUNDS.CREATED_AT.desc(), REFUNDS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = rows.size() > limit;
        List<Record> page = hasMore ? rows.subList(0, limit) : rows;
        List<Refund> refunds = new ArrayList<>(page.size());
        for (Record row : page) {
            refunds.add(toRefund(row));
        }
        return hasMore ? Page.of(refunds, Cursor.of(refunds.getLast().id())) : Page.last(refunds);
    }

    /**
     * The canonical (LATEST) representation of a refund, matching the contract's {@code Refund}
     * schema: the versioning layer renders it down for older versions.
     */
    public Map<String, Object> canonicalObject(Refund refund) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("id", refund.id());
        object.put("payment_intent", refund.paymentIntentId());
        object.put("amount_minor", refund.amountMinor());
        object.put("currency", refund.currency().name());
        object.put("status", refund.status());
        object.put("reason", refund.reason());
        if (refund.entryId() != null) {
            object.put("entry_id", refund.entryId());
        }
        if (refund.failureCode() != null) {
            object.put("failure_code", refund.failureCode());
        }
        object.put("created_at", RFC_3339.format(refund.createdAt()));
        return object;
    }

    private Account account(MerchantId merchant, String code, CurrencyCode currency) {
        return accounts.findByCode(merchant, code, currency)
                .orElseThrow(() -> new IllegalStateException(
                        "merchant " + merchant + " has no " + code + " account in " + currency));
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw new IllegalStateException(
                    "the refund entry was rejected with " + rejected.code() + ": " + rejected.detail());
        }
        return ((PostResult.Posted) result).entry();
    }

    private static Refund toRefund(Record row) {
        return new Refund(row.get(REFUNDS.ID), new MerchantId(row.get(REFUNDS.MERCHANT_ID)),
                row.get(REFUNDS.PAYMENT_INTENT_ID), row.get(REFUNDS.AMOUNT_MINOR),
                CurrencyCode.valueOf(row.get(REFUNDS.CURRENCY)), row.get(REFUNDS.REASON),
                row.get(REFUNDS.STATUS), row.get(REFUNDS.PROCESSOR_REF), row.get(REFUNDS.ENTRY_ID),
                row.get(REFUNDS.SETTLEMENT_ENTRY_ID), row.get(REFUNDS.FAILURE_CODE),
                row.get(REFUNDS.CREATED_AT).toInstant());
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** Transaction one's result: everything the processor call and the completion need. */
    public record RefundPreparation(String refundId, MerchantId merchant, String paymentIntentId,
                                    CurrencyCode currency, long amountMinor, String chargeRef, String attemptId,
                                    String processorKey) {
    }

    /** The processor's answer and how long the call took. */
    public record RefundCall(ProcessorClient.RefundOutcome outcome, int latencyMs) {
    }
}
