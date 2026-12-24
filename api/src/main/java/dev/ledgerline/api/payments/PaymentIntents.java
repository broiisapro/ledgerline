package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.outbox.EventsAtCommit;
import dev.ledgerline.api.payments.es.PaymentIntentAggregate;
import dev.ledgerline.api.payments.es.PaymentIntentEvent;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Payment intents: create, read, cancel, and one method for everything that can happen to a payment.
 * Listing is a separate query, {@link PaymentsListQuery}.
 *
 * <p>Every change is an event in the payment's log, which {@link PaymentEvents} adds together with
 * the row the events then give. A change of the status also writes a
 * {@code payment_intent_transitions} row, with who did it and why, and publishes the matching event
 * when the contract's {@code EventType} vocabulary has one. All of it commits with the caller's
 * transaction, so the methods are {@link Propagation#MANDATORY}.
 *
 * <p>What the status doesn't allow is a {@code 409 invalid_state_transition} with the current state
 * and the allowed actions. When another transaction has changed the payment in the meantime, the
 * change is a {@link ConcurrencyConflictException} and the owner of the transaction repeats it.
 *
 * <p>Three actions deliberately publish nothing: {@code confirm}, {@code refund_partial} and
 * {@code refund_full} have no contract event type ({@code EventType} has no
 * {@code payment_intent.processing} or refund transition on the intent), and a refund publishes its
 * own {@code refund.created} (at creation) and {@code refund.succeeded} (when the processor
 * approves it) with the refund object. Publishing an unlisted type would make the
 * {@code /v1/events} responses fail their own contract validation.
 */
@Component
public class PaymentIntents {

    /** The aggregate type of the internal events that carry a payment's state after a change. */
    public static final String STATE_AGGREGATE = "payment_intent_state";

    private static final DateTimeFormatter RFC_3339 = DateTimeFormatter.ISO_INSTANT;

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final EventPublisher publisher;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;
    private final PaymentIntentRows rows;
    private final PaymentEvents events;
    private final EventsAtCommit atCommit;

    public PaymentIntents(DSLContext dsl, IdGenerator ids, Clock clock, EventPublisher publisher,
            ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions, PaymentIntentRows rows,
            PaymentEvents events, EventsAtCommit atCommit) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.rows = Objects.requireNonNull(rows, "rows");
        this.events = Objects.requireNonNull(events, "events");
        this.atCommit = Objects.requireNonNull(atCommit, "atCommit");
    }

    /** Creates an intent in {@code requires_payment_method}. */
    public PaymentIntent create(MerchantId merchant, long amountMinor, CurrencyCode currency, String description,
            Map<String, String> metadata) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(currency, "currency");
        if (amountMinor <= 0) {
            throw PaymentException.invalidRequest("amount_minor must be positive");
        }
        Map<String, String> safeMetadata = metadata == null ? Map.of() : metadata;
        return inCallerTransactionOrRetrying(() -> {
            String id = ids.next("pi");
            events.create(id, new PaymentIntentEvent.Created(merchant.value(), amountMinor, currency,
                    description == null ? "" : description, safeMetadata), truncatedNow());
            changed(id, merchant);
            return find(merchant, id).orElseThrow();
        });
    }

    /** One intent by id, scoped to the merchant; another merchant's intent does not exist. */
    public Optional<PaymentIntent> find(MerchantId merchant, String id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        Record row = dsl.selectFrom(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.ID.eq(id).and(PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(rows.toIntent(merchant, row));
    }

    /** One intent or a {@code 404 not_found}. */
    public PaymentIntent require(MerchantId merchant, String id) {
        return find(merchant, id).orElseThrow(
                () -> new NotFoundException("No payment intent " + id + " for this merchant."));
    }

    /** Cancels an intent in {@code requires_payment_method}; every other state is a 409. */
    public PaymentIntent cancel(MerchantId merchant, String id, String reason) {
        Objects.requireNonNull(merchant, "merchant");
        PaymentIntent intent = require(merchant, id);
        if (intent.state() != PiState.REQUIRES_PAYMENT_METHOD) {
            throw PaymentException.invalidStateTransition(intent.state(),
                    PaymentIntentStateMachine.allowedActions(intent.state()));
        }
        return inCallerTransactionOrRetrying(() -> changeStatus(events.load(id), new PaymentIntentEvent.Canceled(),
                PiAction.CANCEL, "api", reason == null || reason.isBlank() ? "Canceled" : reason));
    }

    /**
     * Changes the status: checks that it allows the action, adds the event, and records the
     * transition and the outgoing event.
     */
    private PaymentIntent changeStatus(PaymentIntentAggregate before, PaymentIntentEvent event, PiAction action,
            String actor, String reason) {
        if (!PaymentIntentStateMachine.allowedActions(before.status()).contains(action)) {
            throw PaymentException.invalidStateTransition(before.status(),
                    PaymentIntentStateMachine.allowedActions(before.status()));
        }
        Instant now = truncatedNow();
        PaymentIntentAggregate after = append(before, event, now);
        if (action == PiAction.DISPUTE_WON && after.status() != before.statusBeforeDispute()) {
            // refunds that were under way have used up the rest in the meantime
            recordTransition(before.id(), before.status(), before.statusBeforeDispute(), action, actor, reason, now);
            recordTransition(before.id(), before.statusBeforeDispute(), after.status(), PiAction.REFUND_FULL, actor,
                    "Refunded in full during the dispute", now);
        } else {
            recordTransition(before.id(), before.status(), after.status(), action, actor, reason, now);
        }
        PaymentIntent changed = require(new MerchantId(after.merchantId()), after.id());
        eventTypeFor(action).ifPresent(type -> publisher.publish(new DomainEvent(type, "payment_intent", changed.id(),
                changed.merchantId(), canonicalObject(changed), now)));
        return changed;
    }

    private void recordTransition(String id, PiState from, PiState to, PiAction action, String actor, String reason,
            Instant now) {
        dsl.insertInto(PAYMENT_INTENT_TRANSITIONS)
                .columns(PAYMENT_INTENT_TRANSITIONS.ID, PAYMENT_INTENT_TRANSITIONS.PAYMENT_INTENT_ID,
                        PAYMENT_INTENT_TRANSITIONS.FROM_STATUS, PAYMENT_INTENT_TRANSITIONS.TO_STATUS,
                        PAYMENT_INTENT_TRANSITIONS.ACTION, PAYMENT_INTENT_TRANSITIONS.ACTOR,
                        PAYMENT_INTENT_TRANSITIONS.REASON, PAYMENT_INTENT_TRANSITIONS.OCCURRED_AT)
                .values(ids.next("pit"), id, from.wireName(), to.wireName(), action.wireName(), actor, reason,
                        offsetDateTime(now))
                .execute();
    }

    /** Adds an event that leaves the status as it is. */
    private PaymentIntent change(PaymentIntentAggregate before, PaymentIntentEvent event) {
        PaymentIntentAggregate after = append(before, event, truncatedNow());
        return require(new MerchantId(after.merchantId()), after.id());
    }

    private PaymentIntentAggregate append(PaymentIntentAggregate before, PaymentIntentEvent event, Instant now) {
        PaymentIntentAggregate after = events.append(before, event, now);
        changed(after.id(), new MerchantId(after.merchantId()));
        return after;
    }

    /**
     * Announces a change to readers that keep a copy of the payment, with the state the transaction
     * commits. The event is internal: merchants don't see it.
     */
    private void changed(String id, MerchantId merchant) {
        atCommit.publish(id, () -> new DomainEvent("payment_intent.changed", STATE_AGGREGATE, id, merchant,
                canonicalObject(require(merchant, id)), truncatedNow()));
    }

    /** The payment as the caller has read it, or a conflict when it has changed since. */
    private PaymentIntentAggregate unchanged(PaymentIntent read) {
        PaymentIntentAggregate state = events.load(read.id());
        if (state.version() != read.version()) {
            throw new ConcurrencyConflictException("payment intent " + read.id() + " changed version since it was read");
        }
        return state;
    }

    /**
     * The contract's event type for an action, or empty when the contract defines none.
     * {@code payment_intent.created} and {@code payment_intent.processing} are deliberately absent:
     * the spec's {@code EventType} enum does not list them, and the event feed would fail its own
     * contract validation if an unlisted type could be stored.
     */
    static Optional<String> eventTypeFor(PiAction action) {
        return switch (action) {
            case SUCCEED -> Optional.of("payment_intent.succeeded");
            case FAIL -> Optional.of("payment_intent.failed");
            case CANCEL -> Optional.of("payment_intent.canceled");
            case DISPUTE_OPENED -> Optional.of("dispute.opened");
            case DISPUTE_WON -> Optional.of("dispute.won");
            case DISPUTE_LOST -> Optional.of("dispute.lost");
            case CONFIRM, REFUND_PARTIAL, REFUND_FULL -> Optional.empty();
        };
    }

    /**
     * The canonical (LATEST) representation of an intent, the shape the outbox stores and the
     * versioning layer renders down. Timestamps are RFC 3339 strings and the refund summary is
     * {@code {total_minor, count}}, matching the contract's {@code PaymentIntent} schema.
     */
    public Map<String, Object> canonicalObject(PaymentIntent intent) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("id", intent.id());
        object.put("merchant_id", intent.merchantId().value());
        object.put("amount_minor", intent.amountMinor());
        object.put("currency", intent.currency().name());
        object.put("description", intent.description());
        object.put("state", intent.state().wireName());
        if (intent.failureCode() != null) {
            object.put("failure_code", intent.failureCode());
        }
        if (intent.reviewStatus() != null) {
            object.put("review_status", intent.reviewStatus().wireName());
        }
        if (intent.hasPaymentMethod()) {
            Map<String, Object> method = new LinkedHashMap<>();
            method.put("brand", intent.pmBrand());
            method.put("last4", intent.pmLast4());
            method.put("exp_month", intent.pmExpMonth());
            method.put("exp_year", intent.pmExpYear());
            object.put("payment_method", method);
        }
        if (intent.processorRef() != null) {
            object.put("processor_ref", intent.processorRef());
        }
        Map<String, Object> refunds = new LinkedHashMap<>();
        refunds.put("total_minor", intent.amountRefundedMinor());
        refunds.put("count", intent.refundCount());
        object.put("refunds", refunds);
        object.put("metadata", intent.metadata());
        object.put("created_at", RFC_3339.format(intent.createdAt()));
        object.put("updated_at", RFC_3339.format(intent.updatedAt()));
        return object;
    }

    /** Records the reduced card on an intent and moves it to {@code processing}. */
    @Transactional(propagation = Propagation.MANDATORY)
    PaymentIntent confirm(PaymentIntent intent, PaymentConfirmations.ValidatedCard card, String reason) {
        return changeStatus(unchanged(intent), new PaymentIntentEvent.Confirmed(card.brand(), card.last4(),
                card.expMonth(), card.expYear()), PiAction.CONFIRM, "api", reason);
    }

    /** Records an approved charge: the fee, the capture link and the processor's answer. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordChargeApproved(String id, long feeMinor, long amountCapturedMinor,
            String captureEntryId, String actor) {
        return changeStatus(events.load(id),
                new PaymentIntentEvent.ChargeApproved(feeMinor, amountCapturedMinor, captureEntryId),
                PiAction.SUCCEED, actor, "Charge approved");
    }

    /** Records a declined charge: the decline code as the intent's failure code. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordChargeDeclined(String id, String failureCode, String actor) {
        return changeStatus(events.load(id), new PaymentIntentEvent.ChargeDeclined(failureCode), PiAction.FAIL, actor,
                "Charge declined (" + failureCode + ")");
    }

    /** Records that the processor's answer is not known yet; the recovery worker resolves it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordChargeUnknown(String id) {
        return change(events.load(id), new PaymentIntentEvent.ChargeUnknown());
    }

    /**
     * Holds a payment for a review, or lets a held one through. Fails with a conflict when the
     * payment has changed since {@code intent} was read, so a decision can't be made on an outdated
     * state.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordReview(PaymentIntent intent, ReviewStatus status) {
        return change(unchanged(intent), switch (status) {
            case PENDING -> new PaymentIntentEvent.HeldForReview();
            case APPROVED -> new PaymentIntentEvent.ReviewApproved();
            case REJECTED -> throw new IllegalArgumentException("a rejected review fails the payment");
        });
    }

    /**
     * Fails a payment because of the risk check. The processor was never asked, so its outcome
     * stays empty. {@code status} is null for a payment that was blocked without a review. Fails
     * with a conflict when the payment has changed since {@code intent} was read.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordRiskFailure(PaymentIntent intent, String failureCode, ReviewStatus status) {
        PaymentIntentAggregate state = unchanged(intent);
        return status == null
                ? changeStatus(state, new PaymentIntentEvent.Blocked(failureCode), PiAction.FAIL, "system",
                        "Blocked by the risk check")
                : changeStatus(state, new PaymentIntentEvent.ReviewRejected(failureCode), PiAction.FAIL, "api",
                        "Rejected in review");
    }

    /**
     * Reserves {@code amountMinor} for a refund against the intent's remaining refundable amount, so
     * two concurrent refunds can never both pass the limit check. The reservation happens before
     * the processor is called; a declined refund releases it again.
     *
     * @throws PaymentException with {@code REFUND_EXCEEDS_CAPTURED} when the reservation would exceed
     * @throws ConcurrencyConflictException when the payment has changed since {@code intent} was read
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveRefund(PaymentIntent intent, String refundId, long amountMinor) {
        PaymentIntentAggregate state = unchanged(intent);
        if (amountMinor > state.refundableMinor()) {
            throw PaymentException.refundExceedsCaptured(amountMinor, intent.id(), state.amountCapturedMinor(),
                    state.amountRefundedMinor());
        }
        append(state, new PaymentIntentEvent.RefundReserved(refundId, amountMinor), truncatedNow());
    }

    /**
     * Records that the processor paid a refund back. The intent is {@code refunded} only when
     * nothing is left and no other refund is still open, because an open one can be declined and
     * give its amount back.
     *
     * <p>While the refund was at the processor, the customer may have opened a dispute. The money is
     * paid back all the same, so this never refuses: the dispute keeps the status, and winning it
     * leads back to a refunded intent.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRefundSucceeded(String id, String refundId) {
        PaymentIntentAggregate before = events.load(id);
        Instant now = truncatedNow();
        PaymentIntentAggregate after = append(before, new PaymentIntentEvent.RefundSucceeded(refundId), now);
        if (PaymentIntentStateMachine.allowedActions(before.status()).contains(PiAction.REFUND_PARTIAL)) {
            boolean full = after.status() == PiState.REFUNDED;
            recordTransition(id, before.status(), after.status(), full ? PiAction.REFUND_FULL : PiAction.REFUND_PARTIAL,
                    "api", full ? "Refunded in full" : "Partially refunded", now);
        }
    }

    /** Gives back what {@link #reserveRefund} took, after the processor declined the refund. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseRefund(String id, String refundId) {
        append(events.load(id), new PaymentIntentEvent.RefundReleased(refundId), truncatedNow());
    }

    /** Records a dispute the cardholder's bank opened. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDisputeOpened(String id, String disputeId, String reason) {
        changeStatus(events.load(id), new PaymentIntentEvent.DisputeOpened(disputeId), PiAction.DISPUTE_OPENED,
                "processor", reason);
    }

    /**
     * Ends a dispute the merchant won. The intent gets back the status it had, or becomes
     * {@code refunded} if refunds that were under way have used up the rest in the meantime.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDisputeWon(String id, String disputeId, String reason) {
        changeStatus(events.load(id), new PaymentIntentEvent.DisputeWon(disputeId), PiAction.DISPUTE_WON, "processor",
                reason);
    }

    /** Ends a dispute the merchant lost, which is final. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDisputeLost(String id, String disputeId, String reason) {
        changeStatus(events.load(id), new PaymentIntentEvent.DisputeLost(disputeId), PiAction.DISPUTE_LOST,
                "processor", reason);
    }

    /**
     * Records the entry that settled the charge. Returns false when it was settled before, which
     * changes nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean recordSettled(String id, String settlementEntryId) {
        PaymentIntentAggregate state = events.load(id);
        if (state.settlementEntryId() != null) {
            return false;
        }
        // not announced: the settlement entry is not part of the payment that readers copy
        events.append(state, new PaymentIntentEvent.Settled(settlementEntryId), truncatedNow());
        return true;
    }

    /** The merchant of an intent, for callers that only have the id (the recovery worker). */
    @Transactional(propagation = Propagation.MANDATORY)
    public MerchantId merchantOf(String id) {
        return new MerchantId(requireRow(id).get(PAYMENT_INTENTS.MERCHANT_ID));
    }

    /**
     * One intent by id with no merchant scoping. Only the recovery worker — a system process with no
     * request merchant — uses this; everything request-facing goes through
     * {@link #require(MerchantId, String)}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent requireForRecovery(String id) {
        Record row = requireRow(id);
        return rows.toIntent(new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)), row);
    }

    private Record requireRow(String id) {
        Record row = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).fetchOne();
        if (row == null) {
            throw new NotFoundException("No payment intent " + id + ".");
        }
        return row;
    }

    /** The approved charge attempt's processor reference; the refund flow needs it as the charge ref. */
    public Optional<String> processorRef(String id) {
        return rows.processorRef(id);
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** The engine's pattern: join the caller's transaction, or own one with the retry policy. */
    private <T> T inCallerTransactionOrRetrying(java.util.function.Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return work.get();
        }
        return retryPolicy.retry(() -> transactions.inTransaction(work));
    }

    /** The list filters of {@code GET /v1/payment_intents}. */
    public record Filter(Optional<PiState> state, Optional<CurrencyCode> currency, Optional<Instant> createdFrom,
                         Optional<Instant> createdTo, Optional<String> query) {

        public Filter {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(createdFrom, "createdFrom");
            Objects.requireNonNull(createdTo, "createdTo");
            Objects.requireNonNull(query, "query");
        }

        public static Filter none() {
            return new Filter(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                    Optional.empty());
        }
    }
}
