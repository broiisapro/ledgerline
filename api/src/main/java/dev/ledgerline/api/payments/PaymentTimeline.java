package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.DISPUTES;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.payments.risk.RiskDecisionView;
import dev.ledgerline.api.payments.risk.RiskDecisions;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.JournalEntry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;

/**
 * The payment intent timeline (issue #90): one chronological feed of everything that happened to an
 * intent — state transitions with actor and reason, processor attempts with latency and outcome,
 * the ledger entries the intent references (read through {@code LedgerEntries}, the journal's only
 * access point), webhook deliveries, refunds and disputes. The other workstreams' tables are read
 * read-only; nothing here changes them.
 *
 * <p>Items are merged, sorted by {@code (occurred_at, source, id)} — oldest first, as the contract
 * says — and paged with an opaque cursor over that tuple, so a page boundary can never repeat or
 * skip an item.
 */
@Component
public class PaymentTimeline {

    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 100;
    private static final String CURSOR_PREFIX = "tl:";

    private final DSLContext dsl;
    private final PaymentIntents intents;
    private final LedgerEntries entries;
    private final RiskDecisions riskDecisions;

    public PaymentTimeline(DSLContext dsl, PaymentIntents intents, LedgerEntries entries,
            RiskDecisions riskDecisions) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.entries = Objects.requireNonNull(entries, "entries");
        this.riskDecisions = Objects.requireNonNull(riskDecisions, "riskDecisions");
    }

    /** One page of the timeline for an intent the merchant owns (FR-1.10, issue #90). */
    public Timeline timeline(MerchantId merchant, String intentId, Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between " + MIN_LIMIT + " and " + MAX_LIMIT);
        }
        PaymentIntent intent = intents.require(merchant, intentId);
        List<Item> items = new ArrayList<>();
        transitions(items, intentId);
        attempts(items, intentId);
        ledgerEntries(items, merchant, intent);
        deliveries(items, merchant, intentId);
        refunds(items, intentId);
        disputes(items, intentId);
        items.sort(Comparator.comparing(Item::occurredAt).thenComparing(Item::source).thenComparing(Item::id));

        if (!cursor.isNone()) {
            CursorKey from = decode(cursor.value());
            items.removeIf(item -> !after(item, from));
        }
        boolean more = items.size() > limit;
        List<TimelineItem> page = (more ? items.subList(0, limit) : items).stream().map(Item::item).toList();
        String next = more ? encode(items.get(limit - 1)) : null;
        return new Timeline(page, next, riskDecisions.forIntent(merchant.value(), intentId).orElse(null));
    }

    private void transitions(List<Item> items, String intentId) {
        for (Record row : dsl.selectFrom(PAYMENT_INTENT_TRANSITIONS)
                .where(PAYMENT_INTENT_TRANSITIONS.PAYMENT_INTENT_ID.eq(intentId))
                .fetch()) {
            String from = row.get(PAYMENT_INTENT_TRANSITIONS.FROM_STATUS);
            String to = row.get(PAYMENT_INTENT_TRANSITIONS.TO_STATUS);
            items.add(new Item(row.get(PAYMENT_INTENT_TRANSITIONS.OCCURRED_AT).toInstant(), "state",
                    row.get(PAYMENT_INTENT_TRANSITIONS.ID), new TimelineItem(
                            "state_transition",
                            row.get(PAYMENT_INTENT_TRANSITIONS.OCCURRED_AT).toInstant(),
                            from + " -> " + to,
                            new StateTransition(from, to, row.get(PAYMENT_INTENT_TRANSITIONS.ACTOR),
                                    row.get(PAYMENT_INTENT_TRANSITIONS.REASON)),
                            null, null, null, null)));
        }
    }

    private void attempts(List<Item> items, String intentId) {
        for (Record row : dsl.selectFrom(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("payment_intent")
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(intentId)))
                .fetch()) {
            String outcome = attemptOutcome(row.get(PROCESSOR_ATTEMPTS.OUTCOME),
                    row.get(PROCESSOR_ATTEMPTS.ERROR_CLASS));
            String summary = "charge " + outcome;
            if (row.get(PROCESSOR_ATTEMPTS.OUTCOME).equals("declined")) {
                summary = "charge declined (" + row.get(PROCESSOR_ATTEMPTS.DECLINE_CODE) + ")";
            }
            items.add(new Item(row.get(PROCESSOR_ATTEMPTS.CREATED_AT).toInstant(), "processor",
                    row.get(PROCESSOR_ATTEMPTS.ID), new TimelineItem(
                            "processor_attempt",
                            row.get(PROCESSOR_ATTEMPTS.CREATED_AT).toInstant(),
                            summary,
                            null,
                            new ProcessorAttempt(row.get(PROCESSOR_ATTEMPTS.ATTEMPT_NO),
                                    row.get(PROCESSOR_ATTEMPTS.PROCESSOR_REF), outcome,
                                    row.get(PROCESSOR_ATTEMPTS.LATENCY_MS)),
                            null, null, null)));
        }
    }

    /** The contract's processor-attempt outcome vocabulary: approved, declined, timed_out, error, unknown. */
    private static String attemptOutcome(String outcome, String errorClass) {
        if ("unknown".equals(outcome)) {
            return switch (errorClass == null ? "" : errorClass) {
                case "timeout" -> "timed_out";
                case "server_error" -> "error";
                default -> "unknown";
            };
        }
        return "pending".equals(outcome) ? "unknown" : outcome;
    }

    private void ledgerEntries(List<Item> items, MerchantId merchant, PaymentIntent intent) {
        LinkedHashSet<String> entryIds = new LinkedHashSet<>();
        addIfPresent(entryIds, intent.captureEntryId());
        addIfPresent(entryIds, intent.settlementEntryId());
        for (Record refund : dsl.selectFrom(REFUNDS)
                .where(REFUNDS.PAYMENT_INTENT_ID.eq(intent.id()))
                .fetch()) {
            addIfPresent(entryIds, refund.get(REFUNDS.ENTRY_ID));
            addIfPresent(entryIds, refund.get(REFUNDS.SETTLEMENT_ENTRY_ID));
        }
        for (Record dispute : dsl.selectFrom(DISPUTES)
                .where(DISPUTES.PAYMENT_INTENT_ID.eq(intent.id()))
                .fetch()) {
            addIfPresent(entryIds, dispute.get(DISPUTES.OPENED_ENTRY_ID));
            addIfPresent(entryIds, dispute.get(DISPUTES.RESOLUTION_ENTRY_ID));
        }
        for (String entryId : entryIds) {
            Optional<JournalEntry> entry = entries.find(merchant, new EntryId(entryId));
            entry.ifPresent(found -> items.add(new Item(found.createdAt(), "ledger", found.id().value(),
                    new TimelineItem("ledger_entry", found.createdAt(), entrySummary(found), null, null,
                            found.id().value(), null, null))));
        }
    }

    private static String entrySummary(JournalEntry entry) {
        return switch (entry.type()) {
            case PAYMENT_CAPTURE -> "PENDING capture entry posted";
            case REFUND -> "PENDING refund entry posted";
            case SETTLEMENT -> "settlement entry posted";
            case DISPUTE_DEBIT -> "dispute debit posted";
            case DISPUTE_REVERSAL -> "dispute reversal posted";
            case PAYOUT -> "payout entry posted";
            case HOLD -> "hold entry posted";
            case HOLD_RELEASE -> "hold release entry posted";
            case REVERSAL -> "reversal entry posted";
            case FX_CONVERSION -> "FX conversion entry posted";
            default -> entry.type().name().toLowerCase(java.util.Locale.ROOT) + " entry posted";
        };
    }

    private void deliveries(List<Item> items, MerchantId merchant, String intentId) {
        for (Record row : dsl.select(WEBHOOK_DELIVERIES.ID, WEBHOOK_DELIVERIES.STATUS,
                        WEBHOOK_DELIVERIES.ATTEMPT_COUNT, WEBHOOK_DELIVERIES.CREATED_AT, OUTBOX_EVENTS.TYPE)
                .from(WEBHOOK_DELIVERIES)
                .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.ID.eq(WEBHOOK_DELIVERIES.EVENT_ID))
                .where(OUTBOX_EVENTS.MERCHANT_ID.eq(merchant.value())
                        .and(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("payment_intent"))
                        .and(OUTBOX_EVENTS.AGGREGATE_ID.eq(intentId)))
                .fetch()) {
            String status = row.get(WEBHOOK_DELIVERIES.STATUS);
            String summary = row.get(OUTBOX_EVENTS.TYPE) + " "
                    + switch (status) {
                        case "delivered" -> "delivered";
                        case "failed" -> "delivery failed";
                        default -> "delivery pending";
                    };
            items.add(new Item(row.get(WEBHOOK_DELIVERIES.CREATED_AT).toInstant(), "webhook",
                    row.get(WEBHOOK_DELIVERIES.ID), new TimelineItem("webhook_delivery",
                            row.get(WEBHOOK_DELIVERIES.CREATED_AT).toInstant(), summary, null, null, null,
                            row.get(WEBHOOK_DELIVERIES.ID), null)));
        }
    }

    private void refunds(List<Item> items, String intentId) {
        for (Record row : dsl.selectFrom(REFUNDS).where(REFUNDS.PAYMENT_INTENT_ID.eq(intentId)).fetch()) {
            items.add(new Item(row.get(REFUNDS.CREATED_AT).toInstant(), "refund", row.get(REFUNDS.ID),
                    new TimelineItem("refund", row.get(REFUNDS.CREATED_AT).toInstant(),
                            "refund of " + row.get(REFUNDS.AMOUNT_MINOR) + " " + row.get(REFUNDS.CURRENCY)
                                    + " (" + row.get(REFUNDS.STATUS) + ")",
                            null, null, null, null, row.get(REFUNDS.ID))));
        }
    }

    private void disputes(List<Item> items, String intentId) {
        for (Record row : dsl.selectFrom(DISPUTES).where(DISPUTES.PAYMENT_INTENT_ID.eq(intentId)).fetch()) {
            String status = row.get(DISPUTES.STATUS);
            items.add(new Item(row.get(DISPUTES.OPENED_AT).toInstant(), "dispute", row.get(DISPUTES.ID),
                    new TimelineItem("dispute", row.get(DISPUTES.OPENED_AT).toInstant(),
                            "dispute " + status + " over " + row.get(DISPUTES.AMOUNT_MINOR) + " "
                                    + row.get(DISPUTES.CURRENCY),
                            null, null, null, null, null)));
        }
    }

    private static void addIfPresent(LinkedHashSet<String> ids, String id) {
        if (id != null && !id.isBlank()) {
            ids.add(id);
        }
    }

    private static boolean after(Item item, CursorKey from) {
        int time = item.occurredAt().compareTo(from.occurredAt());
        if (time != 0) {
            return time > 0;
        }
        int source = item.source().compareTo(from.source());
        if (source != 0) {
            return source > 0;
        }
        return item.id().compareTo(from.id()) > 0;
    }

    private static String encode(Item item) {
        String raw = CURSOR_PREFIX + epochMicros(item.occurredAt()) + ":" + item.source() + ":" + item.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static CursorKey decode(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!raw.startsWith(CURSOR_PREFIX)) {
                throw new IllegalArgumentException("cursor does not name a timeline position");
            }
            String[] parts = raw.substring(CURSOR_PREFIX.length()).split(":", 3);
            if (parts.length != 3) {
                throw new IllegalArgumentException("cursor is incomplete");
            }
            long micros = Long.parseLong(parts[0]);
            Instant occurredAt = Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                    Math.floorMod(micros, 1_000_000L) * 1_000L);
            return new CursorKey(occurredAt, parts[1], parts[2]);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }

    /** The cursor keeps microsecond precision, the precision the rows are truncated to. */
    private static long epochMicros(Instant instant) {
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L),
                instant.getNano() / 1_000L);
    }

    /** One merged item plus the tuple the cursor pages over. */
    private record Item(Instant occurredAt, String source, String id, TimelineItem item) {
    }

    private record CursorKey(Instant occurredAt, String source, String id) {
    }

    /**
     * One page of the timeline; {@code nextCursor} is null on the last page, and {@code risk} when
     * the payment was never judged.
     */
    public record Timeline(List<TimelineItem> data, String nextCursor, RiskDecisionView risk) {
    }

    /** The contract's {@code TimelineItem}, canonical at LATEST. */
    public record TimelineItem(String type, Instant occurredAt, String summary, StateTransition stateTransition,
                               ProcessorAttempt processorAttempt, String entryId, String webhookDeliveryId,
                               String refundId) {
    }

    /** The contract's state-transition detail. */
    public record StateTransition(String from, String to, String actor, String reason) {
    }

    /** The contract's processor-attempt detail. */
    public record ProcessorAttempt(int attempt, String processorRef, String outcome, Integer latencyMs) {
    }
}
