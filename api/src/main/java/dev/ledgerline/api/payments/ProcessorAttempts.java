package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;

import dev.ledgerline.api.common.IdGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * The {@code processor_attempts} work list of FR-1.11/FR-1.14: one row per processor call, with the
 * deterministic idempotency key the call used. An attempt with {@code outcome='unknown'} plus a due
 * {@code next_lookup_at} is the recovery worker's queue.
 *
 * <p><strong>Exactly-once completion.</strong> Every completion — the confirm flow's tx2 and the
 * recovery worker's resolution — first calls {@link #claimCompletion}: a conditional
 * {@code UPDATE … SET completed_at = ? WHERE id = ? AND completed_at IS NULL}. The row lock makes
 * the two racers serialize, and the loser completes nothing, so a crash between the processor call
 * and tx2 cannot produce a second capture entry when the worker resolves the same attempt.
 *
 * <p>Writes run in the caller's transaction, and the recovery claim uses {@code FOR UPDATE SKIP
 * LOCKED}, so several worker instances cooperate.
 */
@Component
public class ProcessorAttempts {

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;

    public ProcessorAttempts(DSLContext dsl, IdGenerator ids, Clock clock) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The next attempt number for an object and kind: 1, 2, … (attempt one is the normal path). */
    public int nextAttemptNo(String objectType, String objectId, String kind) {
        Integer max = dsl.select(DSL.max(PROCESSOR_ATTEMPTS.ATTEMPT_NO))
                .from(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq(objectType)
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(objectId))
                        .and(PROCESSOR_ATTEMPTS.KIND.eq(kind)))
                .fetchOne(0, Integer.class);
        return max == null ? 1 : max + 1;
    }

    /** Inserts a pending attempt and returns its id. */
    public String insertPending(String objectType, String objectId, String kind, int attemptNo,
            String processorIdempotencyKey) {
        String id = ids.next("att");
        dsl.insertInto(PROCESSOR_ATTEMPTS)
                .columns(PROCESSOR_ATTEMPTS.ID, PROCESSOR_ATTEMPTS.OBJECT_TYPE, PROCESSOR_ATTEMPTS.OBJECT_ID,
                        PROCESSOR_ATTEMPTS.KIND, PROCESSOR_ATTEMPTS.ATTEMPT_NO,
                        PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY, PROCESSOR_ATTEMPTS.OUTCOME,
                        PROCESSOR_ATTEMPTS.CREATED_AT)
                .values(id, objectType, objectId, kind, attemptNo, processorIdempotencyKey, "pending",
                        offsetDateTime(truncatedNow()))
                .execute();
        return id;
    }

    /**
     * Takes the attempt for exactly-once completion. True when this caller may complete it; false
     * when another completion (the other racer) already did, in which case the caller must not post
     * anything.
     */
    public boolean claimCompletion(String attemptId, Instant completedAt) {
        int updated = dsl.update(PROCESSOR_ATTEMPTS)
                .set(PROCESSOR_ATTEMPTS.COMPLETED_AT, offsetDateTime(completedAt))
                .where(PROCESSOR_ATTEMPTS.ID.eq(attemptId).and(PROCESSOR_ATTEMPTS.COMPLETED_AT.isNull()))
                .execute();
        return updated > 0;
    }

    /**
     * Records a terminal outcome for an attempt whose completion was claimed. A null
     * {@code latencyMs} keeps the recorded latency (the recovery path must not overwrite the
     * delivery measurement or the {@code error_class} that says the first response was lost).
     */
    public void recordResolution(String attemptId, String outcome, String processorRef, Long processorFeeMinor,
            String declineCode, Integer latencyMs) {
        var update = dsl.update(PROCESSOR_ATTEMPTS)
                .set(PROCESSOR_ATTEMPTS.OUTCOME, outcome)
                .set(PROCESSOR_ATTEMPTS.PROCESSOR_REF, processorRef)
                .set(PROCESSOR_ATTEMPTS.PROCESSOR_FEE_MINOR, processorFeeMinor)
                .set(PROCESSOR_ATTEMPTS.DECLINE_CODE, declineCode)
                .set(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT, (OffsetDateTime) null);
        if (latencyMs != null) {
            update = update.set(PROCESSOR_ATTEMPTS.LATENCY_MS, latencyMs);
        }
        update.where(PROCESSOR_ATTEMPTS.ID.eq(attemptId)).execute();
    }

    /**
     * Records an unknown outcome, which keeps the attempt open for recovery. Returns false when the
     * attempt was already completed (the recovery worker resolved it first) — the caller must then
     * leave the intent alone.
     */
    public boolean recordUnknownIfOpen(String attemptId, Integer latencyMs, String errorClass,
            Instant nextLookupAt) {
        var update = dsl.update(PROCESSOR_ATTEMPTS)
                .set(PROCESSOR_ATTEMPTS.OUTCOME, "unknown")
                .set(PROCESSOR_ATTEMPTS.ERROR_CLASS, errorClass)
                .set(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT, offsetDateTime(nextLookupAt));
        if (latencyMs != null) {
            update = update.set(PROCESSOR_ATTEMPTS.LATENCY_MS, latencyMs);
        }
        int updated = update
                .where(PROCESSOR_ATTEMPTS.ID.eq(attemptId).and(PROCESSOR_ATTEMPTS.COMPLETED_AT.isNull()))
                .execute();
        return updated > 0;
    }

    /** One attempt row by id, for the flows that complete it in a later transaction. */
    public Record require(String attemptId) {
        Record row = dsl.selectFrom(PROCESSOR_ATTEMPTS).where(PROCESSOR_ATTEMPTS.ID.eq(attemptId)).fetchOne();
        if (row == null) {
            throw new IllegalStateException("no processor attempt " + attemptId);
        }
        return row;
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
