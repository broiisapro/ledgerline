package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * The rounding rule {@link DatabaseInstants} implements is PostgreSQL's, not a guess: each case was
 * checked against {@code '…'::timestamptz} on PostgreSQL 17.11 (without a timezone suffix the
 * output is the same instant in the session zone; the arithmetic is what matters).
 */
class DatabaseInstantsTest {

    @Test
    void roundsDownBelowHalfAMicrosecond() {
        assertEquals(Instant.parse("2026-10-17T00:00:00.123456Z"),
                DatabaseInstants.roundToMicros(Instant.parse("2026-10-17T00:00:00.123456499Z")));
    }

    @Test
    void roundsUpAboveHalfAMicrosecond() {
        assertEquals(Instant.parse("2026-10-17T00:00:00.123457Z"),
                DatabaseInstants.roundToMicros(Instant.parse("2026-10-17T00:00:00.123456789Z")));
    }

    @Test
    void breaksAnExactHalfMicrosecondTowardsTheEvenMicrosecond() {
        assertEquals(Instant.parse("2026-10-17T00:00:00.123456Z"),
                DatabaseInstants.roundToMicros(Instant.parse("2026-10-17T00:00:00.123456500Z")));
        assertEquals(Instant.parse("2026-10-17T00:00:00.123458Z"),
                DatabaseInstants.roundToMicros(Instant.parse("2026-10-17T00:00:00.123457500Z")));
    }

    @Test
    void carriesIntoTheNextSecond() {
        assertEquals(Instant.parse("2026-10-17T00:00:01Z"),
                DatabaseInstants.roundToMicros(Instant.parse("2026-10-17T00:00:00.999999500Z")));
    }

    @Test
    void leavesAnInstantAlreadyAtMicrosecondPrecisionAlone() {
        Instant micros = Instant.parse("2026-10-17T00:00:00.123456Z");
        assertEquals(micros, DatabaseInstants.roundToMicros(micros));
    }
}
