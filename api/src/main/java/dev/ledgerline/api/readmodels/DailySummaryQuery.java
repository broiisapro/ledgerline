package dev.ledgerline.api.readmodels;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * What a merchant took in and gave back per UTC day and currency. A payment counts on the day it
 * succeeded and a refund on the day the processor approved it, which can be a later one.
 */
public interface DailySummaryQuery {

    /** The days from {@code from} to {@code to}, both included, that had a payment or a refund; oldest first. */
    List<DailySummaryRow> rows(MerchantId merchant, LocalDate from, LocalDate to, Optional<CurrencyCode> currency);

    record DailySummaryRow(LocalDate date, CurrencyCode currency, long grossMinor, long feesMinor, long refundsMinor,
                           long netMinor, int paymentsCount, int refundsCount) {
    }
}
