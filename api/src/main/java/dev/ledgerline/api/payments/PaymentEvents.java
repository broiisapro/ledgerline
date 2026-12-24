package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_EVENTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.payments.es.PaymentEventJson;
import dev.ledgerline.api.payments.es.PaymentIntentAggregate;
import dev.ledgerline.api.payments.es.PaymentIntentEvent;
import dev.ledgerline.api.payments.es.SequencedEvent;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only writer of {@code payment_intents}: it adds an event to {@code payment_intent_events} and
 * sets the row to the state the events then give, in the caller's transaction.
 *
 * <p>Writers of one payment take turns: {@link #load} locks its row. The numbers of the events are
 * the guarantee behind that. Of two writers that still add the same number, one gets a
 * {@link ConcurrencyConflictException} and has to repeat its transaction, so no event is lost.
 */
@Component
class PaymentEvents {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentEvents.class);

    private final DSLContext dsl;
    private final IdGenerator ids;

    PaymentEvents(DSLContext dsl, IdGenerator ids) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    /** Creates a payment with its first event. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void create(String id, PaymentIntentEvent.Created created, Instant now) {
        SequencedEvent first = new SequencedEvent(id, 1, now, created);
        PaymentIntentAggregate state = PaymentIntentAggregate.empty().apply(first);
        dsl.insertInto(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.ID, id)
                .set(PAYMENT_INTENTS.MERCHANT_ID, state.merchantId())
                .set(PAYMENT_INTENTS.AMOUNT_MINOR, state.amountMinor())
                .set(PAYMENT_INTENTS.CURRENCY, state.currency().name())
                .set(PAYMENT_INTENTS.STATUS, state.status().wireName())
                .set(PAYMENT_INTENTS.DESCRIPTION, state.description())
                .set(PAYMENT_INTENTS.METADATA, PaymentJson.toJsonb(state.metadata()))
                .set(PAYMENT_INTENTS.VERSION, state.version())
                .set(PAYMENT_INTENTS.CREATED_AT, utc(state.createdAt()))
                .set(PAYMENT_INTENTS.UPDATED_AT, utc(state.updatedAt()))
                .execute();
        insert(first);
    }

    /**
     * The state of a payment, to add the next event to. If the row was changed without an event, by
     * an older version of the application that was still running or by hand, that change is recorded
     * first.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntentAggregate load(String id) {
        // Without the lock, a commit between this query and the next would look like a missing event.
        Record row = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).forUpdate().fetchOne();
        if (row == null) {
            throw new NotFoundException("No payment intent " + id + ".");
        }
        PaymentIntentAggregate state = PaymentIntentAggregate.replay(history(id));
        PaymentIntentEvent.Imported stored = snapshot(row, state.openRefunds());
        return stored.equals(snapshot(state)) ? state : catchUp(row, state);
    }

    /**
     * Adds an event to a payment that was just loaded.
     *
     * @throws ConcurrencyConflictException when another transaction has changed the payment since
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntentAggregate append(PaymentIntentAggregate state, PaymentIntentEvent event, Instant now) {
        SequencedEvent next = new SequencedEvent(state.id(), state.seq() + 1, now, event);
        PaymentIntentAggregate changed = state.apply(next);
        insert(next);
        int updated = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.STATUS, changed.status().wireName())
                .set(PAYMENT_INTENTS.PM_BRAND, changed.pmBrand())
                .set(PAYMENT_INTENTS.PM_LAST4, changed.pmLast4())
                .set(PAYMENT_INTENTS.PM_EXP_MONTH, changed.pmExpMonth())
                .set(PAYMENT_INTENTS.PM_EXP_YEAR, changed.pmExpYear())
                .set(PAYMENT_INTENTS.FAILURE_CODE, changed.failureCode())
                .set(PAYMENT_INTENTS.REVIEW_STATUS,
                        changed.reviewStatus() == null ? null : changed.reviewStatus().wireName())
                .set(PAYMENT_INTENTS.PROCESSOR_OUTCOME, changed.processorOutcome() == null
                        ? null
                        : changed.processorOutcome().name().toLowerCase(Locale.ROOT))
                .set(PAYMENT_INTENTS.FEE_MINOR, changed.feeMinor())
                .set(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR, changed.amountCapturedMinor())
                .set(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR, changed.amountRefundedMinor())
                .set(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE,
                        changed.statusBeforeDispute() == null ? null : changed.statusBeforeDispute().wireName())
                .set(PAYMENT_INTENTS.CAPTURE_ENTRY_ID, changed.captureEntryId())
                .set(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID, changed.settlementEntryId())
                .set(PAYMENT_INTENTS.VERSION, changed.version())
                .set(PAYMENT_INTENTS.UPDATED_AT, utc(changed.updatedAt()))
                .where(PAYMENT_INTENTS.ID.eq(state.id()).and(PAYMENT_INTENTS.VERSION.eq(state.version())))
                .execute();
        if (updated == 0) {
            throw conflict(state.id());
        }
        return changed;
    }

    /** A payment's events in order. */
    List<SequencedEvent> history(String id) {
        return dsl.selectFrom(PAYMENT_INTENT_EVENTS)
                .where(PAYMENT_INTENT_EVENTS.INTENT_ID.eq(id))
                .orderBy(PAYMENT_INTENT_EVENTS.SEQ)
                .fetch(row -> new SequencedEvent(id, row.get(PAYMENT_INTENT_EVENTS.SEQ),
                        row.get(PAYMENT_INTENT_EVENTS.OCCURRED_AT).toInstant(),
                        PaymentEventJson.read(row.get(PAYMENT_INTENT_EVENTS.TYPE),
                                row.get(PAYMENT_INTENT_EVENTS.PAYLOAD))));
    }

    private PaymentIntentAggregate catchUp(Record row, PaymentIntentAggregate recorded) {
        String id = row.get(PAYMENT_INTENTS.ID);
        LOG.warn("payment {} was changed without an event after event {}; recording its state now", id,
                recorded.seq());
        PaymentIntentAggregate state = recorded;
        if (state.status() == null) {
            state = add(state, id, row.get(PAYMENT_INTENTS.CREATED_AT).toInstant(), new PaymentIntentEvent.Created(
                    row.get(PAYMENT_INTENTS.MERCHANT_ID), row.get(PAYMENT_INTENTS.AMOUNT_MINOR),
                    CurrencyCode.valueOf(row.get(PAYMENT_INTENTS.CURRENCY)), row.get(PAYMENT_INTENTS.DESCRIPTION),
                    PaymentJson.fromJsonb(row.get(PAYMENT_INTENTS.METADATA))));
        }
        Map<String, Long> openRefunds = dsl.select(REFUNDS.ID, REFUNDS.AMOUNT_MINOR)
                .from(REFUNDS)
                .where(REFUNDS.PAYMENT_INTENT_ID.eq(id).and(REFUNDS.STATUS.eq("pending")))
                .fetchMap(REFUNDS.ID, REFUNDS.AMOUNT_MINOR);
        return add(state, id, row.get(PAYMENT_INTENTS.UPDATED_AT).toInstant(), snapshot(row, openRefunds));
    }

    private PaymentIntentAggregate add(PaymentIntentAggregate state, String id, Instant at,
            PaymentIntentEvent event) {
        SequencedEvent next = new SequencedEvent(id, state.seq() + 1, at, event);
        PaymentIntentAggregate changed = state.apply(next);
        insert(next);
        return changed;
    }

    private void insert(SequencedEvent event) {
        int inserted = dsl.insertInto(PAYMENT_INTENT_EVENTS)
                .set(PAYMENT_INTENT_EVENTS.ID, ids.next("pie"))
                .set(PAYMENT_INTENT_EVENTS.INTENT_ID, event.intentId())
                .set(PAYMENT_INTENT_EVENTS.SEQ, event.seq())
                .set(PAYMENT_INTENT_EVENTS.TYPE, PaymentEventJson.type(event.event()))
                .set(PAYMENT_INTENT_EVENTS.PAYLOAD, PaymentEventJson.payload(event.event()))
                .set(PAYMENT_INTENT_EVENTS.OCCURRED_AT, utc(event.occurredAt()))
                .onConflict(PAYMENT_INTENT_EVENTS.INTENT_ID, PAYMENT_INTENT_EVENTS.SEQ)
                .doNothing()
                .execute();
        if (inserted == 0) {
            throw conflict(event.intentId());
        }
    }

    private static PaymentIntentEvent.Imported snapshot(Record row, Map<String, Long> openRefunds) {
        return new PaymentIntentEvent.Imported(state(row.get(PAYMENT_INTENTS.STATUS)),
                row.get(PAYMENT_INTENTS.PM_BRAND), row.get(PAYMENT_INTENTS.PM_LAST4),
                row.get(PAYMENT_INTENTS.PM_EXP_MONTH), row.get(PAYMENT_INTENTS.PM_EXP_YEAR),
                row.get(PAYMENT_INTENTS.FAILURE_CODE), ReviewStatus.fromWire(row.get(PAYMENT_INTENTS.REVIEW_STATUS)),
                row.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME) == null
                        ? null
                        : ProcessorOutcome.valueOf(row.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME).toUpperCase(Locale.ROOT)),
                row.get(PAYMENT_INTENTS.FEE_MINOR), row.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR),
                row.get(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR),
                state(row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE)), row.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID),
                row.get(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID), row.get(PAYMENT_INTENTS.VERSION), openRefunds);
    }

    /** What an import of this state would say, or null when there is no payment yet. */
    private static PaymentIntentEvent.Imported snapshot(PaymentIntentAggregate state) {
        if (state.status() == null) {
            return null;
        }
        return new PaymentIntentEvent.Imported(state.status(), state.pmBrand(), state.pmLast4(), state.pmExpMonth(),
                state.pmExpYear(), state.failureCode(), state.reviewStatus(), state.processorOutcome(),
                state.feeMinor(), state.amountCapturedMinor(), state.amountRefundedMinor(),
                state.statusBeforeDispute(), state.captureEntryId(), state.settlementEntryId(), state.version(),
                state.openRefunds());
    }

    private static PiState state(String wireName) {
        return wireName == null
                ? null
                : PiState.fromWire(wireName)
                        .orElseThrow(() -> new IllegalStateException("unknown intent state: " + wireName));
    }

    private static ConcurrencyConflictException conflict(String id) {
        return new ConcurrencyConflictException(
                "payment intent " + id + " changed since it was read; the transaction must be retried");
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
