package dev.ledgerline.api.payouts;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A merchant's payout schedule: {@code daily} at one UTC hour, or {@code manual}. The instant of
 * the last change comes from the injected clock.
 */
public record PayoutSchedule(PayoutScheduleMode mode, Optional<Integer> hourUtc, Instant updatedAt) {

    public PayoutSchedule {
        Objects.requireNonNull(mode, "mode");
        hourUtc = Objects.requireNonNull(hourUtc, "hourUtc");
        Objects.requireNonNull(updatedAt, "updatedAt");
        if (mode == PayoutScheduleMode.DAILY && hourUtc.isEmpty()) {
            throw new IllegalArgumentException("a daily schedule needs its UTC hour");
        }
        if (mode == PayoutScheduleMode.MANUAL && hourUtc.isPresent()) {
            throw new IllegalArgumentException("a manual schedule has no UTC hour");
        }
    }
}
