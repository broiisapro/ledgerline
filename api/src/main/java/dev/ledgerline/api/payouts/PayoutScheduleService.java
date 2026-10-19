package dev.ledgerline.api.payouts;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.PAYOUT_SCHEDULES;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import java.time.Clock;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;

/**
 * Reads and writes a merchant's payout schedule (FR-1.16). New merchants get a {@code manual} row
 * in the provisioning transaction ({@link PayoutScheduleDefaults}); a merchant that predates that
 * row reads as {@code manual} without one being written, so a GET never mutates.
 *
 * <p>{@link #update} is an upsert, which is what makes the PUT naturally idempotent for an
 * identical body. The {@code Idempotency-Key} header the contract declares on the operation is
 * accepted by the server (the idempotency filter owns mutating {@code POST}/{@code PATCH} only).
 */
@Component
public class PayoutScheduleService {

    private final DSLContext dsl;
    private final Clock clock;

    public PayoutScheduleService(DSLContext dsl, Clock clock) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The merchant's schedule; a merchant without a row reads as {@code manual}. */
    public PayoutSchedule get(MerchantId merchant) {
        Objects.requireNonNull(merchant, "merchant");
        Record row = dsl.selectFrom(PAYOUT_SCHEDULES)
                .where(PAYOUT_SCHEDULES.MERCHANT_ID.eq(merchant.value()))
                .fetchOne();
        if (row != null) {
            return new PayoutSchedule(PayoutScheduleMode.fromWire(row.get(PAYOUT_SCHEDULES.MODE)).orElseThrow(),
                    Optional.ofNullable(row.get(PAYOUT_SCHEDULES.TIME_UTC)).map(LocalTime::getHour),
                    row.get(PAYOUT_SCHEDULES.UPDATED_AT).toInstant());
        }
        OffsetDateTime createdAt = dsl.select(MERCHANTS.CREATED_AT)
                .from(MERCHANTS)
                .where(MERCHANTS.ID.eq(merchant.value()))
                .fetchOptional(MERCHANTS.CREATED_AT)
                .orElseThrow(() -> new NotFoundException("No such merchant."));
        return new PayoutSchedule(PayoutScheduleMode.MANUAL, Optional.empty(), createdAt.toInstant());
    }

    /**
     * Sets the schedule: {@code daily} at {@code hourUtc} (0-23), or {@code manual} with no hour.
     * An out-of-range hour or a manual schedule carrying one is a {@code 400 invalid_request}.
     */
    public PayoutSchedule update(MerchantId merchant, PayoutScheduleMode mode, Integer hourUtc) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(mode, "mode");
        if (mode == PayoutScheduleMode.DAILY) {
            if (hourUtc == null || hourUtc < 0 || hourUtc > 23) {
                throw new IllegalArgumentException("a daily payout schedule needs hour_utc between 0 and 23");
            }
        } else if (hourUtc != null) {
            throw new IllegalArgumentException("a manual payout schedule must not carry hour_utc");
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        dsl.insertInto(PAYOUT_SCHEDULES)
                .columns(PAYOUT_SCHEDULES.MERCHANT_ID, PAYOUT_SCHEDULES.MODE, PAYOUT_SCHEDULES.TIME_UTC,
                        PAYOUT_SCHEDULES.UPDATED_AT)
                .values(merchant.value(), mode.wireName(),
                        hourUtc == null ? null : LocalTime.of(hourUtc, 0), now)
                .onConflict(PAYOUT_SCHEDULES.MERCHANT_ID)
                .doUpdate()
                .set(PAYOUT_SCHEDULES.MODE, mode.wireName())
                .set(PAYOUT_SCHEDULES.TIME_UTC, hourUtc == null ? null : LocalTime.of(hourUtc, 0))
                .set(PAYOUT_SCHEDULES.UPDATED_AT, now)
                .execute();
        return get(merchant);
    }
}
