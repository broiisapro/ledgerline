package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.CONSUMER_DEDUPE;
import static dev.ledgerline.db.jooq.Tables.CONSUMER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;

import dev.ledgerline.api.streaming.Topics;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/**
 * How far each read model is behind: the age of the oldest committed event it has not handled. It is
 * measured from the outbox, so it also grows while the relay or the broker is down.
 */
public class ReadModelStatus {

    private final boolean enabled;
    private final DSLContext dsl;
    private final Clock clock;
    private final long settleNanos;
    private final Map<String, Progress> consumers = new LinkedHashMap<>();

    ReadModelStatus(boolean enabled, List<ReadModel> readModels, DSLContext dsl, Clock clock, Duration settleTime) {
        this.enabled = enabled;
        this.dsl = dsl;
        this.clock = clock;
        this.settleNanos = settleTime.toNanos();
        if (enabled) {
            readModels.forEach(model -> consumers.put(model.consumer(), new Progress(model)));
        }
    }

    /** Whether the API answers from the read models. */
    public boolean enabled() {
        return enabled;
    }

    /** The consumers that run, none while the read models are off. */
    public List<String> consumers() {
        return List.copyOf(consumers.keySet());
    }

    /** Zero when the consumer has handled everything. */
    public Duration lag(String consumer) {
        return consumers.get(consumer).lag();
    }

    /**
     * Remembers up to which event number everything is handled, so that a look doesn't go through the
     * whole outbox. A number is taken before its transaction commits; it therefore has to be a settle
     * time old before it counts.
     */
    private final class Progress {

        private final ReadModel model;
        private long handledUpTo;
        private long candidate = -1;
        private long candidateSeenAt;
        private long position;

        Progress(ReadModel model) {
            this.model = model;
        }

        synchronized Duration lag() {
            startOverAfterARebuild();
            OffsetDateTime oldest = dsl.select(DSL.min(OUTBOX_EVENTS.OCCURRED_AT))
                    .from(OUTBOX_EVENTS)
                    .where(OUTBOX_EVENTS.SEQ.gt(handledUpTo)
                            .and(OUTBOX_EVENTS.AGGREGATE_TYPE.in(Topics.aggregateTypesOf(model.topics())))
                            .and(DSL.notExists(DSL.selectOne().from(CONSUMER_DEDUPE)
                                    .where(CONSUMER_DEDUPE.CONSUMER.eq(model.consumer())
                                            .and(CONSUMER_DEDUPE.EVENT_ID.eq(OUTBOX_EVENTS.ID))))))
                    .fetchOne(0, OffsetDateTime.class);
            if (oldest == null) {
                everythingIsHandled();
                return Duration.ZERO;
            }
            Duration lag = Duration.between(oldest.toInstant(), clock.instant());
            return lag.isNegative() ? Duration.ZERO : lag;
        }

        private void everythingIsHandled() {
            long now = System.nanoTime();
            if (candidate >= 0) {
                if (now - candidateSeenAt < settleNanos) {
                    return;
                }
                handledUpTo = candidate;
            }
            Long highest = dsl.select(DSL.max(OUTBOX_EVENTS.SEQ)).from(OUTBOX_EVENTS).fetchOne(0, Long.class);
            candidate = highest == null ? -1 : highest;
            candidateSeenAt = now;
        }

        /** A rebuild begins at the first message again, which is the only way a position goes back. */
        private void startOverAfterARebuild() {
            long current = dsl.select(DSL.coalesce(DSL.sum(CONSUMER_OFFSETS.NEXT_OFFSET), 0L))
                    .from(CONSUMER_OFFSETS)
                    .where(CONSUMER_OFFSETS.CONSUMER.eq(model.consumer()))
                    .fetchOne(0, Long.class);
            if (current < position) {
                handledUpTo = 0;
                candidate = -1;
            }
            position = current;
        }
    }
}
