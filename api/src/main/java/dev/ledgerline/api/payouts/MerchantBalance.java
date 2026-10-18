package dev.ledgerline.api.payouts;

import dev.ledgerline.core.CurrencyCode;
import java.util.Objects;

/**
 * One currency's merchant balance in normal-side presentation (FR-1.4): what the merchant has
 * unsettled ({@code pendingMinor}), what has settled ({@code postedMinor}), and what can be paid
 * out right now ({@code availableMinor}, never PENDING funds).
 */
public record MerchantBalance(CurrencyCode currency, long pendingMinor, long postedMinor, long availableMinor) {

    public MerchantBalance {
        Objects.requireNonNull(currency, "currency");
    }
}
