package dev.ledgerline.api.risk;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;
import static org.jooq.impl.DSL.avg;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.count;
import static org.jooq.impl.DSL.exists;
import static org.jooq.impl.DSL.inline;
import static org.jooq.impl.DSL.selectOne;
import static org.jooq.impl.DSL.stddevSamp;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/**
 * What a merchant's past payments looked like at a given instant. Every query asks what had happened
 * by {@code now}, from the transition and refund times instead of today's status, so judging an old
 * payment again sees the history of its own day and not everything that came after.
 *
 * <p>A payment belongs to the window it was created in. It counts from the moment it succeeded, also
 * when it was refunded or disputed later.
 */
@Component
public class RiskHistory {

    private final DSLContext dsl;

    public RiskHistory(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    /**
     * Average and spread of the merchant's succeeded payments in one currency.
     *
     * @param judgedIntentId the payment being judged, which is never part of its own history
     */
    public RiskFeatures.AmountHistory amounts(MerchantId merchant, String judgedIntentId, CurrencyCode currency,
                                              Instant now, Duration window) {
        return dsl.select(count(), coalesce(avg(PAYMENT_INTENTS.AMOUNT_MINOR), inline(BigDecimal.ZERO)),
                        // one payment has no spread
                        coalesce(stddevSamp(PAYMENT_INTENTS.AMOUNT_MINOR), inline(BigDecimal.ZERO)))
                .from(PAYMENT_INTENTS)
                .where(succeededInWindow(merchant, judgedIntentId, now, window))
                .and(PAYMENT_INTENTS.CURRENCY.eq(currency.name()))
                .fetchSingle(row -> new RiskFeatures.AmountHistory(row.value1(), row.value2(), row.value3()));
    }

    /**
     * The merchant's succeeded payments in every currency, and how many of them had money refunded.
     * Payments are counted, not amounts, so currencies never have to be added together.
     */
    public RiskFeatures.RefundHistory refunds(MerchantId merchant, String judgedIntentId, Instant now,
                                              Duration window) {
        Condition refunded = exists(selectOne().from(REFUNDS)
                .where(REFUNDS.PAYMENT_INTENT_ID.eq(PAYMENT_INTENTS.ID))
                .and(REFUNDS.STATUS.eq("succeeded"))
                .and(REFUNDS.CREATED_AT.le(utc(now))));
        return dsl.select(count(), count().filterWhere(refunded))
                .from(PAYMENT_INTENTS)
                .where(succeededInWindow(merchant, judgedIntentId, now, window))
                .fetchSingle(row -> new RiskFeatures.RefundHistory(row.value1(), row.value2()));
    }

    /** The window is half-open like the velocity window: created exactly {@code window} ago is out. */
    private static Condition succeededInWindow(MerchantId merchant, String judgedIntentId, Instant now,
                                               Duration window) {
        return PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value())
                .and(PAYMENT_INTENTS.CREATED_AT.gt(utc(now.minus(window))))
                .and(PAYMENT_INTENTS.CREATED_AT.le(utc(now)))
                .and(PAYMENT_INTENTS.ID.ne(judgedIntentId))
                .and(exists(selectOne().from(PAYMENT_INTENT_TRANSITIONS)
                        .where(PAYMENT_INTENT_TRANSITIONS.PAYMENT_INTENT_ID.eq(PAYMENT_INTENTS.ID))
                        .and(PAYMENT_INTENT_TRANSITIONS.TO_STATUS.eq("succeeded"))
                        .and(PAYMENT_INTENT_TRANSITIONS.OCCURRED_AT.le(utc(now)))));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
