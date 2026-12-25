package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The merchant's event feed behind {@code /v1/events}: the transactional outbox is the
 * source of truth, so every row here is exactly the event some business transaction committed.
 *
 * <p>Events are stored canonically at LATEST; {@code api_version} on the response names the version
 * the request asked for, and the version-transform advice renders the object down to it.
 */
@Component
public class EventFeedService {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 100;

    private final DSLContext dsl;

    public EventFeedService(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** The merchant's events, newest first, optionally filtered by type or aggregate. */
    public Page<StoredEvent> list(MerchantId merchant, String type, String aggregateId, String cursor, int limit,
            ApiVersion requestVersion) {
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between " + MIN_LIMIT + " and " + MAX_LIMIT);
        }
        Condition condition = visibleTo(merchant);
        if (type != null && !type.isBlank()) {
            condition = condition.and(OUTBOX_EVENTS.TYPE.eq(type));
        }
        if (aggregateId != null && !aggregateId.isBlank()) {
            condition = condition.and(OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId));
        }
        if (cursor != null && !cursor.isBlank()) {
            condition = condition.and(OUTBOX_EVENTS.SEQ.lt(decodeCursor(cursor)));
        }
        List<Record> rows = dsl.selectFrom(OUTBOX_EVENTS)
                .where(condition)
                .orderBy(OUTBOX_EVENTS.SEQ.desc())
                .limit(limit + 1)
                .fetch();
        boolean more = rows.size() > limit;
        List<Record> page = more ? rows.subList(0, limit) : rows;
        Optional<Cursor> next = more
                ? Optional.of(new Cursor(encodeCursor(page.get(page.size() - 1).get(OUTBOX_EVENTS.SEQ))))
                : Optional.empty();
        return new Page<>(page.stream().map(row -> view(row, requestVersion)).toList(), next);
    }

    public StoredEvent get(MerchantId merchant, String id, ApiVersion requestVersion) {
        Record row = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.ID.eq(id).and(visibleTo(merchant)))
                .fetchOne();
        if (row == null) {
            throw new NotFoundException("No such event: " + id);
        }
        return view(row, requestVersion);
    }

    /** The merchant's events, without the internal ones that carry a payment's state. */
    private static Condition visibleTo(MerchantId merchant) {
        return OUTBOX_EVENTS.MERCHANT_ID.eq(merchant.value())
                .and(OUTBOX_EVENTS.AGGREGATE_TYPE.ne(PaymentIntents.STATE_AGGREGATE));
    }

    private static StoredEvent view(Record row, ApiVersion requestVersion) {
        JsonNode object = JSON.readTree(row.get(OUTBOX_EVENTS.API_OBJECT).data());
        return new StoredEvent(row.get(OUTBOX_EVENTS.ID), row.get(OUTBOX_EVENTS.TYPE), requestVersion.value(),
                DateTimeFormatter.ISO_INSTANT.format(row.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant()),
                new EventData(object));
    }

    static String encodeCursor(long sequence) {
        String cursor = "evt:" + sequence;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(cursor.getBytes(StandardCharsets.UTF_8));
    }

    static long decodeCursor(String cursor) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith("evt:")) {
                throw new IllegalArgumentException("cursor does not name an event");
            }
            return Long.parseLong(decoded.substring("evt:".length()));
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }

    /** The contract's {@code Event}. */
    public record StoredEvent(String id, String type, String apiVersion, String created, EventData data) {
    }

    /** The contract's {@code EventData}: the canonical object under {@code object}. */
    public record EventData(JsonNode object) {
    }
}
