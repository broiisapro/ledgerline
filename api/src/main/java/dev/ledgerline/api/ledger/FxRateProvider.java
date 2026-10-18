package dev.ledgerline.api.ledger;

import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * The source of FX mid rates (FR-1.9). The default is the bundled synthetic table; the optional
 * {@code boc-valet} provider fetches the Bank of Canada's daily indicative rates and falls back to
 * the synthetic table on any error.
 */
public interface FxRateProvider {

    /**
     * The mid rate for converting one major unit of {@code from} into {@code to} on the business
     * date, at {@link dev.ledgerline.core.FxMath#RATE_SCALE} decimal places.
     */
    BigDecimal rate(CurrencyCode from, CurrencyCode to, LocalDate businessDate);

    /** The value the API records as the quote's source ({@code fixed} or {@code boc-valet}). */
    String source();
}
