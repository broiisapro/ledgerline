package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.RM_MERCHANT_DAILY_SUMMARY;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/** Reads the rows {@link DailySummaryReadModel} keeps. */
class ReadModelDailySummaryQuery implements DailySummaryQuery {

    private final DSLContext dsl;

    ReadModelDailySummaryQuery(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    public List<DailySummaryRow> rows(MerchantId merchant, LocalDate from, LocalDate to,
            Optional<CurrencyCode> currency) {
        return dsl.selectFrom(RM_MERCHANT_DAILY_SUMMARY)
                .where(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID.eq(merchant.value())
                        .and(RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE.between(from, to))
                        .and(currency.map(wanted -> RM_MERCHANT_DAILY_SUMMARY.CURRENCY.eq(wanted.name()))
                                .orElse(DSL.noCondition())))
                .orderBy(RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE, RM_MERCHANT_DAILY_SUMMARY.CURRENCY)
                .fetch(row -> new DailySummaryRow(row.get(RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE),
                        CurrencyCode.valueOf(row.get(RM_MERCHANT_DAILY_SUMMARY.CURRENCY)),
                        row.get(RM_MERCHANT_DAILY_SUMMARY.GROSS_MINOR), row.get(RM_MERCHANT_DAILY_SUMMARY.FEES_MINOR),
                        row.get(RM_MERCHANT_DAILY_SUMMARY.REFUNDS_MINOR), row.get(RM_MERCHANT_DAILY_SUMMARY.NET_MINOR),
                        row.get(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT),
                        row.get(RM_MERCHANT_DAILY_SUMMARY.REFUNDS_COUNT)));
    }
}
