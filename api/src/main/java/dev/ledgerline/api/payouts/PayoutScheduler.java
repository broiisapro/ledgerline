package dev.ledgerline.api.payouts;

import static dev.ledgerline.db.jooq.Tables.ACCOUNTS;
import static dev.ledgerline.db.jooq.Tables.PAYOUT_SCHEDULES;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/**
 * The daily payout run (FR-1.16): every {@code daily} merchant whose UTC time the injected clock has
 * reached is paid out once per currency with an available balance. Once the day's payout for a
 * currency exists, the unique {@code (merchant_id, currency, payout_date)} index makes every later
 * tick a no-op, so the run is safe to poll repeatedly.
 */
@Component
public class PayoutScheduler {

    /** The {@code payout_schedules.mode} value of a daily schedule. */
    private static final String DAILY = "daily";

    private final DSLContext dsl;
    private final Payouts payouts;
    private final Clock clock;

    public PayoutScheduler(DSLContext dsl, Payouts payouts, Clock clock) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.payouts = Objects.requireNonNull(payouts, "payouts");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Runs every payout that is due now.
     *
     * @return the number of payouts created and submitted
     */
    public int runDue() {
        LocalTime now = LocalTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        List<String> due = dsl.select(PAYOUT_SCHEDULES.MERCHANT_ID)
                .from(PAYOUT_SCHEDULES)
                .where(PAYOUT_SCHEDULES.MODE.eq(DAILY)
                        .and(PAYOUT_SCHEDULES.TIME_UTC.isNotNull())
                        .and(PAYOUT_SCHEDULES.TIME_UTC.le(now)))
                .fetch(PAYOUT_SCHEDULES.MERCHANT_ID);
        int created = 0;
        for (String merchantId : due) {
            MerchantId merchant = new MerchantId(merchantId);
            for (CurrencyCode currency : balanceCurrencies(merchantId)) {
                if (payouts.runScheduled(merchant, currency).isPresent()) {
                    created++;
                }
            }
        }
        return created;
    }

    private List<CurrencyCode> balanceCurrencies(String merchantId) {
        return dsl.select(ACCOUNTS.CURRENCY)
                .from(ACCOUNTS)
                .where(ACCOUNTS.MERCHANT_ID.eq(merchantId)
                        .and(ACCOUNTS.CODE.eq(Payouts.MERCHANT_BALANCE_CODE)))
                .orderBy(ACCOUNTS.CURRENCY)
                .fetch(record -> CurrencyCode.valueOf(record.get(ACCOUNTS.CURRENCY)));
    }
}
