package dev.ledgerline.api.processor.events;

import static dev.ledgerline.db.jooq.Tables.WORKER_CURSORS;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient.EventPage;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.ProcessorClientException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The one processor feed consumer: it reads {@code ProcessorClient.events(cursor,
 * limit)} with the cursor persisted in {@code worker_cursors}, applies each event through the
 * {@link ProcessorEventListener} that claims its type, and advances the cursor in the same
 * transaction as the effects — so a crash re-delivers a page and the listeners' per-event
 * idempotency makes that a no-op, and a committed page is never re-read.
 *
 * <p>The feed call itself runs outside any transaction (FR-1.19); the cursor is only advanced once
 * every event of the page was applied. If the processor no longer knows the stored cursor (its
 * in-memory state was reset), the cursor is cleared and the feed is re-read from the start, which
 * the idempotent listeners absorb.
 */
@Component
public class ProcessorEventConsumer {

    /** The {@code worker_cursors.name} this consumer owns. */
    public static final String CURSOR_NAME = "processor_events";

    private static final Logger LOG = LoggerFactory.getLogger(ProcessorEventConsumer.class);

    private final ProcessorClient processor;
    private final DSLContext dsl;
    private final TransactionHelper transactions;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final List<ProcessorEventListener> listeners;
    private final Clock clock;
    private final int batchSize;
    private final int maxPagesPerPoll;

    public ProcessorEventConsumer(ProcessorClient processor, DSLContext dsl, TransactionHelper transactions,
            ConcurrencyRetryPolicy retryPolicy, List<ProcessorEventListener> listeners, Clock clock,
            @Value("${ledgerline.processor.events.batch-size:100}") int batchSize,
            @Value("${ledgerline.processor.events.max-pages-per-poll:10}") int maxPagesPerPoll) {
        this.processor = Objects.requireNonNull(processor, "processor");
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.listeners = List.copyOf(Objects.requireNonNull(listeners, "listeners"));
        this.clock = Objects.requireNonNull(clock, "clock");
        if (batchSize < 1 || batchSize > 100) {
            throw new IllegalArgumentException("ledgerline.processor.events.batch-size must be 1-100");
        }
        this.batchSize = batchSize;
        this.maxPagesPerPoll = Math.max(1, maxPagesPerPoll);
    }

    /**
     * One poll: reads and applies feed pages until the feed is drained or {@code maxPagesPerPoll}
     * pages were applied.
     *
     * @return the number of events applied
     */
    public int pollOnce() {
        int applied = 0;
        for (int pageNo = 0; pageNo < maxPagesPerPoll; pageNo++) {
            String cursor = cursor();
            EventPage page;
            try {
                page = processor.events(cursor, batchSize);
            } catch (RuntimeException failure) {
                if (cursor != null && isUnknownCursor(failure)) {
                    LOG.warn("the processor feed does not know cursor {}; re-reading from the start", cursor);
                    clearCursor();
                    continue;
                }
                throw failure;
            }
            List<ProcessorEvent> events = page.events();
            if (events.isEmpty()) {
                return applied;
            }
            // two pollers can apply the same page at once; the one that loses applies it again, and the
            // listeners skip what the other one committed
            retryPolicy.retry(() -> {
                transactions.inTransaction(() -> {
                    for (ProcessorEvent event : events) {
                        dispatch(event);
                    }
                    saveCursor(events.getLast().id());
                });
                return null;
            });
            applied += events.size();
            if (events.size() < batchSize) {
                return applied;
            }
        }
        return applied;
    }

    /** One event to the listener(s) that claim its type; unclaimed types are ignored by design. */
    private void dispatch(ProcessorEvent event) {
        boolean handled = false;
        for (ProcessorEventListener listener : listeners) {
            if (listener.eventTypes().contains(event.type())) {
                listener.apply(event);
                handled = true;
            }
        }
        if (!handled) {
            LOG.debug("no listener claims processor event {} ({})", event.type(), event.id());
        }
    }

    private String cursor() {
        return dsl.select(WORKER_CURSORS.CURSOR)
                .from(WORKER_CURSORS)
                .where(WORKER_CURSORS.NAME.eq(CURSOR_NAME))
                .fetchOne(WORKER_CURSORS.CURSOR);
    }

    private void saveCursor(String eventId) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        dsl.insertInto(WORKER_CURSORS)
                .columns(WORKER_CURSORS.NAME, WORKER_CURSORS.CURSOR, WORKER_CURSORS.UPDATED_AT)
                .values(CURSOR_NAME, eventId, now)
                .onConflict(WORKER_CURSORS.NAME)
                .doUpdate()
                .set(WORKER_CURSORS.CURSOR, eventId)
                .set(WORKER_CURSORS.UPDATED_AT, now)
                .execute();
    }

    private void clearCursor() {
        dsl.update(WORKER_CURSORS)
                .set(WORKER_CURSORS.CURSOR, (String) null)
                .set(WORKER_CURSORS.UPDATED_AT, OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .where(WORKER_CURSORS.NAME.eq(CURSOR_NAME))
                .execute();
    }

    /**
     * The simulator throws {@code IllegalArgumentException} for a cursor it does not know in-process
     * and answers {@code 400} over HTTP; both mean "read from the start".
     */
    private static boolean isUnknownCursor(RuntimeException failure) {
        if (failure instanceof ProcessorClientException client && "http_400".equals(client.errorClass())) {
            return true;
        }
        return failure instanceof IllegalArgumentException
                && failure.getMessage() != null
                && failure.getMessage().contains("unknown event cursor");
    }
}
