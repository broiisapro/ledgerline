package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Payment intents (FR-1.10, FR-1.11): create, read, list, cancel, and the transition API the rest
 * of the payments workstream (disputes, recovery, refunds) uses (decision K29).
 *
 * <p>{@link #transition(String, PiAction, String, String)} is {@link Propagation#MANDATORY}: the
 * caller owns the transaction that contains the effect, the transition row and the event, so they
 * commit together (FR-1.19). It validates against {@link PaymentIntentStateMachine} — the
 * three-argument form answers {@code dispute_won} from the row's {@code status_before_dispute}
 * (decision K15) — updates the row under its optimistic {@code version}, writes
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

    private static final DateTimeFormatter RFC_3339 = DateTimeFormatter.ISO_INSTANT;

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final EventPublisher publisher;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;

    public PaymentIntents(DSLContext dsl, IdGenerator ids, Clock clock, EventPublisher publisher,
            ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
    }

    /** Creates an intent in {@code requires_payment_method} (FR-1.11). */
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
            return find(merchant, id).orElseThrow();
        });
    }

    /** One intent by id, scoped to the merchant; another merchant's intent does not exist (K10). */
    public Optional<PaymentIntent> find(MerchantId merchant, String id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        Record row = dsl.selectFrom(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.ID.eq(id).and(PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(toIntent(row, refundSummary(merchant, List.of(id)).getOrDefault(id, Summary.EMPTY),
                processorRefOrNull(id)));
    }

    /** One intent or a {@code 404 not_found}. */
    public PaymentIntent require(MerchantId merchant, String id) {
        return find(merchant, id).orElseThrow(
                () -> new NotFoundException("No payment intent " + id + " for this merchant."));
    }

    /** One page of intents, newest first, filtered by state, currency, creation range and a search. */
    public Page<PaymentIntent> list(MerchantId merchant, Filter filter, Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(filter, "filter");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value());
        if (filter.state().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.STATUS.eq(filter.state().get().wireName()));
        }
        if (filter.currency().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.CURRENCY.eq(filter.currency().get().name()));
        }
        if (filter.createdFrom().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.CREATED_AT.ge(offsetDateTime(filter.createdFrom().get())));
        }
        if (filter.createdTo().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.CREATED_AT.le(offsetDateTime(filter.createdTo().get())));
        }
        if (filter.query().isPresent()) {
            String pattern = "%" + filter.query().get() + "%";
            condition = condition.and(DSL.lower(PAYMENT_INTENTS.ID).like(DSL.lower(DSL.val(pattern)))
                    .or(DSL.lower(PAYMENT_INTENTS.DESCRIPTION).like(DSL.lower(DSL.val(pattern)))));
        }
        if (!cursor.isNone()) {
            MerchantId owner = merchant;
            PaymentIntent cursorIntent = find(owner, cursor.value())
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(PAYMENT_INTENTS.CREATED_AT, PAYMENT_INTENTS.ID)
                    .lt(offsetDateTime(cursorIntent.createdAt()), cursorIntent.id()));
        }
        List<Record> rows = dsl.selectFrom(PAYMENT_INTENTS)
                .where(condition)
                .orderBy(PAYMENT_INTENTS.CREATED_AT.desc(), PAYMENT_INTENTS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = rows.size() > limit;
        List<Record> page = hasMore ? rows.subList(0, limit) : rows;
        List<String> pageIds = page.stream().map(row -> row.get(PAYMENT_INTENTS.ID)).toList();
        Map<String, Summary> summaries = refundSummary(merchant, pageIds);
        Map<String, String> refs = processorRefs(pageIds);
        List<PaymentIntent> intents = new ArrayList<>(page.size());
        for (Record row : page) {
            String id = row.get(PAYMENT_INTENTS.ID);
            intents.add(toIntent(row, summaries.getOrDefault(id, Summary.EMPTY), refs.get(id)));
        }
        return hasMore ? Page.of(intents, Cursor.of(intents.getLast().id())) : Page.last(intents);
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
     * The one place a payment intent changes state (FR-1.10, decision K29): validate, update under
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
     * {@code {total_minor, count}}, matching the contract's {@code PaymentIntent} schema (FR-1.21).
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

    /** Records where a held payment stands in its review. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordReview(String id, ReviewStatus status) {
        return updateRiskFields(id, null, status);
    }

    /**
     * Records why the risk check failed a payment. The processor was never asked, so its outcome
     * stays empty. {@code status} is null for a payment that was blocked without a review.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent recordRiskFailure(String id, String failureCode, ReviewStatus status) {
        return updateRiskFields(id, failureCode, status);
    }

    private PaymentIntent updateRiskFields(String id, String failureCode, ReviewStatus status) {
        Record row = requireRow(id);
        int updated = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.FAILURE_CODE, failureCode)
                .set(PAYMENT_INTENTS.REVIEW_STATUS, status == null ? null : status.wireName())
                .set(PAYMENT_INTENTS.VERSION, PAYMENT_INTENTS.VERSION.plus(1L))
                .set(PAYMENT_INTENTS.UPDATED_AT, offsetDateTime(truncatedNow()))
                .where(PAYMENT_INTENTS.ID.eq(id).and(PAYMENT_INTENTS.VERSION.eq(row.get(PAYMENT_INTENTS.VERSION))))
                .execute();
        if (updated == 0) {
            throw new ConcurrencyConflictException("payment intent " + id + " changed version since it was read");
        }
        return find(new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)), id).orElseThrow();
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
        return find(new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)), id).orElseThrow();
    }

    /**
     * Reserves {@code amountMinor} against the intent's remaining refundable amount, under the
     * row's version so two concurrent refunds can never both pass the limit check (FR-1.15). The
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
        MerchantId merchant = new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID));
        return toIntent(row, refundSummary(merchant, List.of(id)).getOrDefault(id, Summary.EMPTY),
                processorRefOrNull(id));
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
        return Optional.ofNullable(processorRefOrNull(id));
    }

    /** The approved charge attempt's processor reference, or null before a charge is approved. */
    private String processorRefOrNull(String id) {
        return dsl.select(PROCESSOR_ATTEMPTS.PROCESSOR_REF)
                .from(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("payment_intent")
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(id))
                        .and(PROCESSOR_ATTEMPTS.KIND.eq("charge"))
                        .and(PROCESSOR_ATTEMPTS.PROCESSOR_REF.isNotNull()))
                .orderBy(PROCESSOR_ATTEMPTS.ATTEMPT_NO.asc())
                .limit(1)
                .fetchOptional(PROCESSOR_ATTEMPTS.PROCESSOR_REF)
                .orElse(null);
    }

    private Map<String, String> processorRefs(List<String> intentIds) {
        if (intentIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> refs = new LinkedHashMap<>();
        for (Record row : dsl.select(PROCESSOR_ATTEMPTS.OBJECT_ID, PROCESSOR_ATTEMPTS.PROCESSOR_REF)
                .from(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("payment_intent")
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.in(intentIds))
                        .and(PROCESSOR_ATTEMPTS.KIND.eq("charge"))
                        .and(PROCESSOR_ATTEMPTS.PROCESSOR_REF.isNotNull()))
                .orderBy(PROCESSOR_ATTEMPTS.ATTEMPT_NO.asc())
                .fetch()) {
            refs.putIfAbsent(row.get(PROCESSOR_ATTEMPTS.OBJECT_ID), row.get(PROCESSOR_ATTEMPTS.PROCESSOR_REF));
        }
        return refs;
    }

    private Map<String, Summary> refundSummary(MerchantId merchant, List<String> intentIds) {
        if (intentIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Summary> summaries = new LinkedHashMap<>();
        for (Record row : dsl.select(REFUNDS.PAYMENT_INTENT_ID, DSL.count().as("refund_count"),
                        DSL.coalesce(DSL.sum(REFUNDS.AMOUNT_MINOR), 0L).as("refund_total"))
                .from(REFUNDS)
                .where(REFUNDS.MERCHANT_ID.eq(merchant.value())
                        .and(REFUNDS.PAYMENT_INTENT_ID.in(intentIds))
                        .and(REFUNDS.STATUS.ne("failed")))
                .groupBy(REFUNDS.PAYMENT_INTENT_ID)
                .fetch()) {
            summaries.put(row.get(REFUNDS.PAYMENT_INTENT_ID),
                    new Summary(row.get("refund_total", Long.class), row.get("refund_count", Integer.class)));
        }
        return summaries;
    }

    private static PaymentIntent toIntent(Record row, Summary summary, String processorRef) {
        return new PaymentIntent(
                row.get(PAYMENT_INTENTS.ID),
                new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)),
                row.get(PAYMENT_INTENTS.AMOUNT_MINOR),
                CurrencyCode.valueOf(row.get(PAYMENT_INTENTS.CURRENCY)),
                row.get(PAYMENT_INTENTS.DESCRIPTION),
                PiState.fromWire(row.get(PAYMENT_INTENTS.STATUS))
                        .orElseThrow(() -> new IllegalStateException("unknown intent state")),
                row.get(PAYMENT_INTENTS.FAILURE_CODE),
                ReviewStatus.fromWire(row.get(PAYMENT_INTENTS.REVIEW_STATUS)),
                row.get(PAYMENT_INTENTS.PM_BRAND),
                row.get(PAYMENT_INTENTS.PM_LAST4),
                row.get(PAYMENT_INTENTS.PM_EXP_MONTH),
                row.get(PAYMENT_INTENTS.PM_EXP_YEAR),
                processorRef,
                row.get(PAYMENT_INTENTS.FEE_MINOR),
                row.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR),
                row.get(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR),
                summary.count(),
                row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE),
                row.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID),
                row.get(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID),
                PaymentJson.fromJsonb(row.get(PAYMENT_INTENTS.METADATA)),
                row.get(PAYMENT_INTENTS.VERSION),
                row.get(PAYMENT_INTENTS.CREATED_AT).toInstant(),
                row.get(PAYMENT_INTENTS.UPDATED_AT).toInstant());
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** The engine's pattern: join the caller's transaction, or own one with the retry policy. */
    private <T> T inCallerTransactionOrRetrying(java.util.function.Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return work.get();
        }
        return retryPolicy.retry(() -> transactions.inTransaction(work));
    }

    /** The refund totals already reserved or approved, for the intent's refund summary. */
    private record Summary(long total, long count) {

        static final Summary EMPTY = new Summary(0, 0);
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
