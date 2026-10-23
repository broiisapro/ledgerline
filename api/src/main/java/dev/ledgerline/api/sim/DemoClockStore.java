package dev.ledgerline.api.sim;

import static dev.ledgerline.db.jooq.Tables.DEMO_CLOCK;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record2;

/**
 * The persisted floor of the demo clock (decision K45).
 *
 * <p>{@code SimClock}'s offset lives in memory, so a restarted api used to fall back to wall time
 * while rows written on the advanced clock (a {@code processor_attempts.next_lookup_at}, a
 * settlement date) stayed in the future. Demo mode therefore records the clock's offset and the
 * simulated instant after every {@code /sim-control/clock/advance}: wall time plus that offset
 * continues the clock in real time across a restart, and the instant is the floor, so a restart
 * can never restore an earlier instant — not even when the wall clock moves backwards.
 *
 * <p>Only demo mode creates this bean and only the demo clock path calls it, so a normal
 * deployment never reads the table. The row is a single one enforced by the schema
 * ({@code id = 1}); a save is a plain upsert.
 */
public final class DemoClockStore {

    /** The single row's key; the table's check constraint allows nothing else. */
    private static final short ROW = 1;

    private final DSLContext dsl;

    public DemoClockStore(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    /** The last persisted clock state, empty on a fresh database or before the first advance. */
    public Optional<State> restored() {
        Record2<OffsetDateTime, Long> row = dsl.select(DEMO_CLOCK.SIMULATED_AT, DEMO_CLOCK.OFFSET_MICROS)
                .from(DEMO_CLOCK)
                .where(DEMO_CLOCK.ID.eq(ROW))
                .fetchOne();
        return Optional.ofNullable(row).map(found -> new State(
                found.value1().toInstant(), Duration.ofNanos(found.value2() * 1_000L)));
    }

    /** Records the clock state as the new restart floor, never moving the stored instant back. */
    public void save(Instant simulatedAt, Duration offset) {
        OffsetDateTime instant = OffsetDateTime.ofInstant(
                simulatedAt.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        long offsetMicros = offset.toNanos() / 1_000L;
        dsl.insertInto(DEMO_CLOCK)
                .columns(DEMO_CLOCK.ID, DEMO_CLOCK.SIMULATED_AT, DEMO_CLOCK.OFFSET_MICROS)
                .values(ROW, instant, offsetMicros)
                .onConflict(DEMO_CLOCK.ID)
                .doUpdate()
                .set(DEMO_CLOCK.SIMULATED_AT, instant)
                .set(DEMO_CLOCK.OFFSET_MICROS, offsetMicros)
                // two concurrent advances can finish out of order; the later instant wins and the
                // pair stays consistent instead of pairing a newer instant with an older offset
                .where(DEMO_CLOCK.SIMULATED_AT.lt(instant))
                .execute();
    }

    /** The persisted clock: the offset against wall time and the instant it produced. */
    public record State(Instant simulatedAt, Duration offset) {

        public State {
            Objects.requireNonNull(simulatedAt, "simulatedAt");
            Objects.requireNonNull(offset, "offset");
        }
    }
}
