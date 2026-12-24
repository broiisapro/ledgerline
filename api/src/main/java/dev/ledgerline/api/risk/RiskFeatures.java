package dev.ledgerline.api.risk;

import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Everything the rules look at for one payment, fixed at the moment it is judged. The evaluation
 * reads nothing else, so the same snapshot always gives the same decision.
 *
 * @param now               when the payment is judged
 * @param merchantCreatedAt when the merchant signed up
 * @param priorCardAttempts when the same card was tried before at this merchant, in any order and
 *                          without the payment being judged; it may reach further back than the window
 * @param amountHistory     the merchant's succeeded payments in the same currency
 * @param refundHistory     the merchant's succeeded payments and how many of them were refunded
 */
public record RiskFeatures(Instant now, long amountMinor, CurrencyCode currency, String cardCountry, String ipCountry,
                           Instant merchantCreatedAt, List<Instant> priorCardAttempts, AmountHistory amountHistory,
                           RefundHistory refundHistory) {

    public RiskFeatures {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(cardCountry, "cardCountry");
        Objects.requireNonNull(ipCountry, "ipCountry");
        Objects.requireNonNull(merchantCreatedAt, "merchantCreatedAt");
        priorCardAttempts = List.copyOf(priorCardAttempts);
        Objects.requireNonNull(amountHistory, "amountHistory");
        Objects.requireNonNull(refundHistory, "refundHistory");
    }

    /** Average and sample standard deviation, both in minor units; zero when there is no history. */
    public record AmountHistory(int samples, BigDecimal mean, BigDecimal standardDeviation) {
        public static final AmountHistory NONE = new AmountHistory(0, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    public record RefundHistory(int succeededPayments, int refundedPayments) {
        public static final RefundHistory NONE = new RefundHistory(0, 0);
    }
}
