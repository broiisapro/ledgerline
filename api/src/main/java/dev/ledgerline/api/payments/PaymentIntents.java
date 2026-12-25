package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.outbox.EventsAtCommit;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.Transition;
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
 * Payment intents: create, read, cancel, and the transition API that
 * disputes, recovery and refunds use. Listing is a separate query, {@link PaymentsListQuery}.
 *
 * <p>{@link #transition(String, PiAction, String, String)} is {@link Propagation#MANDATORY}: the
 * caller owns the transaction that contains the effect, the transition row and the event, so they
 * commit together. It validates against {@link PaymentIntentStateMachine} — the
 * three-argument form answers {@code dispute_won} from the row's {@code status_before_dispute}
 * — updates the row under its optimistic {@code version}, writes
 * {@code payment_intent_transitions}, and publishes the matching event when the action has one in
 * the contract's {@code EventType} vocabulary. An illegal action is a
 * {@code 409 invalid_state_transition} that carries the current state and the allowed actions.
 *
 * <p>Three actions deliberately publish nothing: {@code confirm}, {@code refund_partial} and
 * {@code refund_full} have no contract event type ({@code EventType} has no
 * {@code payment_intent.processing} or refund transition on the intent), and a refund publishes its
 * own {@code refund.created} (at creation) and {@code refund.succeeded} (when the processor
 * approves it) with the refund object. Publishing an unlisted type would make the
 * {@code /v1/events} responses fail their own contract validation.
 *
 * <p>Every write either joins the caller's transaction or owns one with the shared
 * {@link ConcurrencyRetryPolicy}, exactly like the ledger engine.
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
    private final EventsAtCommit atCommit;

    public PaymentIntents(DSLContext dsl, IdGenerator ids, Clock clock, EventPublisher publisher,
            ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions, PaymentIntentRows rows,
            EventsAtCommit atCommit) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.rows = Objects.requireNonNull(rows, "rows");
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
            Instant now = truncatedNow();
            dsl.insertInto(PAYMENT_INTENTS)
                    .set(PAYMENT_INTENTS.ID, id)
                    .set(PAYMENT_INTENTS.MERCHANT_ID, merchant.value())
                    .set(PAYMENT_INTENTS.AMOUNT_MINOR, amountMinor)
                    .set(PAYMENT_INTENTS.CURRENCY, currency.name())
                    .set(PAYMENT_INTENTS.STATUS, PiState.REQUIRES_PAYMENT_METHOD.wireName())
                    .set(PAYMENT_INTENTS.DESCRIPTION, description == null ? "" : description)
                    .set(PAYMENT_INTENTS.METADATA, PaymentJson.toJsonb(safeMetadata))
                    .set(PAYMENT_INTENTS.CREATED_AT, offsetDateTime(now))
                    .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(now))
                    .execute();
            changed(id);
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
        return inCallerTransactionOrRetrying(() -> transition(id, PiAction.CANCEL, "api",
                reason == null || reason.isBlank() ? "Canceled" : reason));
    }

    /**
     * The one place a payment intent changes state: validate, update under
     * the row's version, record the transition and publish the matching event — all in the caller's
     * transaction.
     *
     * @throws PaymentException with {@code INVALID_STATE_TRANSITION} when the action is not legal
     * @throws ConcurrencyConflictException when the row changed since it was read
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent transition(String id, PiAction action, String actor, String reason) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(actor, "actor");
        if (!List.of("api", "system", "processor", "dashboard").contains(actor)) {
            throw new IllegalArgumentException("actor must be api, system, processor or dashboard: " + actor);
        }
        Record row = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).fetchOne();
        if (row == null) {
            throw new NotFoundException("No payment intent " + id + ".");
        }
        PiState current = PiState.fromWire(row.get(PAYMENT_INTENTS.STATUS))
                .orElseThrow(() -> new IllegalStateException("unknown intent state: "
                        + row.get(PAYMENT_INTENTS.STATUS)));
        PiState statusBeforeDispute = row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE) == null
                ? null
                : PiState.fromWire(row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE)).orElse(null);
        Transition transition = PaymentIntentStateMachine.next(current, action, statusBeforeDispute);
        if (transition instanceof Transition.Illegal illegal) {
            throw PaymentException.invalidStateTransition(current, illegal.allowed());
        }
        PiState next = ((Transition.Allowed) transition).next();

        Instant now = truncatedNow();
        int updated = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.STATUS, next.wireName())
                .set(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE, action == PiAction.DISPUTE_OPENED
                        ? current.wireName()
                        : row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE))
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(now))
                .where(PAYMENT_INTENTS.ID.eq(id).and(PAYMENT_INTENTS.VERSION.eq(row.get(PAYMENT_INTENTS.VERSION))))
                .execute();
        if (updated == 0) {
            throw new ConcurrencyConflictException(
                    "payment intent " + id + " changed version since it was read; the transaction must be retried");
        }
        changed(id);

        dsl.insertInto(PAYMENT_INTENT_TRANSITIONS)
                .columns(PAYMENT_INTENT_TRANSITIONS.ID, PAYMENT_INTENT_TRANSITIONS.PAYMENT_INTENT_ID,
                        PAYMENT_INTENT_TRANSITIONS.FROM_STATUS, PAYMENT_INTENT_TRANSITIONS.TO_STATUS,
                        PAYMENT_INTENT_TRANSITIONS.ACTION, PAYMENT_INTENT_TRANSITIONS.ACTOR,
                        PAYMENT_INTENT_TRANSITIONS.REASON, PAYMENT_INTENT_TRANSITIONS.OCCURRED_AT)
                .values(ids.next("pit"), id, current.wireName(), next.wireName(), action.wireName(), actor,
                        reason == null ? "" : reason, offsetDateTime(now))
                .execute();

        MerchantId merchant = new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID));
        PaymentIntent updatedIntent = find(merchant, id).orElseThrow();
        eventTypeFor(action).ifPresent(type -> {
            DomainEvent event = new DomainEvent(type, "payment_intent", id, merchant,
                    canonicalObject(updatedIntent), now);
            publisher.publish(event);
        });
        return updatedIntent;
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

    /**
     * Records the reduced card on an intent and moves it to {@code processing} (tx1 of the confirm
     * flow). The transition itself publishes no event: {@code payment_intent.processing} is not in
     * the contract's event vocabulary.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordPaymentMethod(String id, String brand, String last4, int expMonth, int expYear) {
        Record row = requireRow(id);
        Instant now = truncatedNow();
        int updated = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.PM_BRAND, brand)
                .set(PAYMENT_INTENTS.PM_LAST4, last4)
                .set(PAYMENT_INTENTS.PM_EXP_MONTH, expMonth)
                .set(PAYMENT_INTENTS.PM_EXP_YEAR, expYear)
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(now))
                .where(PAYMENT_INTENTS.ID.eq(id).and(PAYMENT_INTENTS.VERSION.eq(row.get(PAYMENT_INTENTS.VERSION))))
                .execute();
        if (updated == 0) {
            throw new ConcurrencyConflictException("payment intent " + id + " changed version since it was read");
        }
        changed(id);
        return find(new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)), id).orElseThrow();
    }

    /** Records an approved charge: the fee, the capture link and the processor's answer. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordChargeApproved(String id, long feeMinor, long amountCapturedMinor,
            String captureEntryId) {
        return updateChargeFields(id, feeMinor, amountCapturedMinor, captureEntryId, "approved", null);
    }

    /** Records a declined charge: the decline code as the intent's failure code. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordChargeDeclined(String id, String failureCode) {
        return updateChargeFields(id, null, null, null, "declined", failureCode);
    }

    /** Records that the processor's answer is not known yet; the recovery worker resolves it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordChargeUnknown(String id) {
        return updateChargeFields(id, null, null, null, "unknown", null);
    }

    /**
     * Records where a held payment stands in its review. Fails with a conflict when the payment has
     * changed since {@code intent} was read, so a decision can't be made on an outdated state.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordReview(PaymentIntent intent, ReviewStatus status) {
        return updateRiskFields(intent, null, status);
    }

    /**
     * Records why the risk check failed a payment. The processor was never asked, so its outcome
     * stays empty. {@code status} is null for a payment that was blocked without a review. Fails
     * with a conflict when the payment has changed since {@code intent} was read.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordRiskFailure(PaymentIntent intent, String failureCode, ReviewStatus status) {
        return updateRiskFields(intent, failureCode, status);
    }

    private PaymentIntent updateRiskFields(PaymentIntent intent, String failureCode, ReviewStatus status) {
        int updated = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.FAILURE_CODE, failureCode)
                .set(PAYMENT_INTENTS.REVIEW_STATUS, status == null ? null : status.wireName())
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(truncatedNow()))
                .where(PAYMENT_INTENTS.ID.eq(intent.id()).and(PAYMENT_INTENTS.VERSION.eq(intent.version())))
                .execute();
        if (updated == 0) {
            throw new ConcurrencyConflictException(
                    "payment intent " + intent.id() + " changed version since it was read");
        }
        changed(intent.id());
        return require(intent.merchantId(), intent.id());
    }

    private PaymentIntent updateChargeFields(String id, Long feeMinor, Long amountCapturedMinor,
            String captureEntryId, String processorOutcome, String failureCode) {
        Record row = requireRow(id);
        var update = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.PROCESSOR_OUTCOME, processorOutcome)
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(truncatedNow()));
        if (feeMinor != null) {
            update = update.set(PAYMENT_INTENTS.FEE_MINOR, feeMinor);
        }
        if (amountCapturedMinor != null) {
            update = update.set(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR, amountCapturedMinor);
        }
        if (captureEntryId != null) {
            update = update.set(PAYMENT_INTENTS.CAPTURE_ENTRY_ID, captureEntryId);
        }
        if (failureCode != null) {
            update = update.set(PAYMENT_INTENTS.FAILURE_CODE, failureCode);
        }
        int updated = update
                .where(PAYMENT_INTENTS.ID.eq(id).and(PAYMENT_INTENTS.VERSION.eq(row.get(PAYMENT_INTENTS.VERSION))))
                .execute();
        if (updated == 0) {
            throw new ConcurrencyConflictException("payment intent " + id + " changed version since it was read");
        }
        changed(id);
        return find(new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)), id).orElseThrow();
    }

    /**
     * Reserves {@code amountMinor} against the intent's remaining refundable amount, under the
     * row's version so two concurrent refunds can never both pass the limit check. The
     * reservation happens before the processor is called; a declined refund releases it again.
     *
     * @throws PaymentException with {@code REFUND_EXCEEDS_CAPTURED} when the reservation would exceed
     * @throws ConcurrencyConflictException when the row changed since it was read
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent reserveRefund(String id, long amountMinor) {
        Record row = requireRow(id);
        long captured = row.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR);
        long alreadyRefunded = row.get(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR);
        if (alreadyRefunded + amountMinor > captured) {
            throw PaymentException.refundExceedsCaptured(amountMinor, id, captured, alreadyRefunded);
        }
        int updated = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR,
                        PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR.plus(amountMinor))
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(truncatedNow()))
                .where(PAYMENT_INTENTS.ID.eq(id)
                        .and(PAYMENT_INTENTS.VERSION.eq(row.get(PAYMENT_INTENTS.VERSION))))
                .execute();
        if (updated == 0) {
            throw new ConcurrencyConflictException("payment intent " + id + " changed version since it was read");
        }
        changed(id);
        return find(new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)), id).orElseThrow();
    }

    /** Releases a reservation made by {@link #reserveRefund(String, long)} after a declined refund. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseRefundReservation(String id, long amountMinor) {
        dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR,
                        PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR.minus(amountMinor))
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(truncatedNow()))
                .where(PAYMENT_INTENTS.ID.eq(id)
                        .and(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR.ge(amountMinor)))
                .execute();
        changed(id);
    }

    /**
     * Moves an intent on after one of its refunds succeeded; the refund's own row must say so
     * already. The intent is {@code refunded} only when nothing is left and no other refund is still
     * open, because an open one can be declined and give its amount back.
     *
     * <p>While the refund was at the processor, the customer may have opened a dispute. The money is
     * paid back all the same, so this never refuses: the dispute keeps the status, and winning it
     * leads back to a refunded intent.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRefundSucceeded(String id) {
        // Of two refunds that finish at once, the second must see the first as finished, or neither
        // would complete the refund. Their ledger entries already make them take turns at the
        // merchant's balance; the lock keeps this right without relying on that.
        Record row = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).forUpdate().fetchOne();
        if (row == null) {
            throw new NotFoundException("No payment intent " + id + ".");
        }
        PiState state = PiState.fromWire(row.get(PAYMENT_INTENTS.STATUS)).orElseThrow();
        if (PaymentIntentStateMachine.allowedActions(state).contains(PiAction.REFUND_PARTIAL)) {
            if (isRefundedInFull(row)) {
                transition(id, PiAction.REFUND_FULL, "api", "Refunded in full");
            } else {
                transition(id, PiAction.REFUND_PARTIAL, "api", "Partially refunded");
            }
            return;
        }
        dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE, state == PiState.DISPUTED
                        ? PiState.PARTIALLY_REFUNDED.wireName()
                        : row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE))
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(truncatedNow()))
                .where(PAYMENT_INTENTS.ID.eq(id))
                .execute();
        changed(id);
    }

    /**
     * Announces a change to readers that keep a copy of the payment, with the state the transaction
     * commits. The event is internal: merchants don't see it.
     */
    private void changed(String id) {
        atCommit.publish(id, () -> {
            MerchantId merchant = new MerchantId(requireRow(id).get(PAYMENT_INTENTS.MERCHANT_ID));
            return new DomainEvent("payment_intent.changed", STATE_AGGREGATE, id, merchant,
                    canonicalObject(require(merchant, id)), truncatedNow());
        });
    }

    /**
     * Ends a dispute the merchant won. The intent gets back the status it had, or becomes
     * {@code refunded} if refunds that were under way have used up the rest in the meantime.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDisputeWon(String id, String reason) {
        PaymentIntent restored = transition(id, PiAction.DISPUTE_WON, "processor", reason);
        if (restored.state() == PiState.PARTIALLY_REFUNDED && isRefundedInFull(requireRow(id))) {
            transition(id, PiAction.REFUND_FULL, "processor", "Refunded in full during the dispute");
        }
    }

    private boolean isRefundedInFull(Record intent) {
        long left = intent.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR) - intent.get(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR);
        return left == 0 && !dsl.fetchExists(REFUNDS, REFUNDS.PAYMENT_INTENT_ID.eq(intent.get(PAYMENT_INTENTS.ID))
                .and(REFUNDS.STATUS.eq("pending")));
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
