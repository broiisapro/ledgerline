package dev.ledgerline.api.payouts;

import static dev.ledgerline.db.jooq.Tables.PAYOUT_SCHEDULES;

import dev.ledgerline.api.auth.MerchantCreated;
import dev.ledgerline.api.auth.MerchantCreatedListener;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/**
 * Gives every new merchant a {@code manual} payout schedule in the provisioning transaction
 * (decision K11), so {@code GET /v1/payout_schedules} always has a real {@code updated_at} to
 * return and the daily scheduler never has to guess. Idempotent through
 * {@code ON CONFLICT DO NOTHING}: re-provisioning cannot fail on an existing row.
 */
@Component
public class PayoutScheduleDefaults implements MerchantCreatedListener {

    private final DSLContext dsl;
    private final Clock clock;

    public PayoutScheduleDefaults(DSLContext dsl, Clock clock) {
        this.dsl = dsl;
        this.clock = clock;
    }

    @Override
    public void merchantCreated(MerchantCreated event) {
        dsl.insertInto(PAYOUT_SCHEDULES)
                .columns(PAYOUT_SCHEDULES.MERCHANT_ID, PAYOUT_SCHEDULES.MODE, PAYOUT_SCHEDULES.TIME_UTC,
                        PAYOUT_SCHEDULES.UPDATED_AT)
                .values(event.merchantId().value(), PayoutScheduleMode.MANUAL.wireName(), null,
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .onConflict(PAYOUT_SCHEDULES.MERCHANT_ID)
                .doNothing()
                .execute();
    }
}
