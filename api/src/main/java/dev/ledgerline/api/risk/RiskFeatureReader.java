package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Collects what the rules look at for one payment, as it stood at a given moment. Live decisions and
 * backtests both use it, so the same rules reach the same decision in both.
 */
@Component
class RiskFeatureReader {

    /**
     * How many attempts beyond the limit are still counted, so a decision says how large a burst was
     * while one card can't make the check slow.
     */
    private static final int COUNTED_BEYOND_LIMIT = 1_000;

    private final RiskHistory history;
    private final RiskDecisionStore decisions;

    RiskFeatureReader(RiskHistory history, RiskDecisionStore decisions) {
        this.history = Objects.requireNonNull(history, "history");
        this.decisions = Objects.requireNonNull(decisions, "decisions");
    }

    /** What is known about the payment itself, whenever it is judged. */
    record Payment(MerchantId merchant, Instant merchantCreatedAt, String intentId, long amountMinor,
                   CurrencyCode currency, String cardFingerprint, String cardCountry, String ipCountry) {
    }

    RiskFeatures read(RiskRules rules, Payment payment, Instant now) {
        MerchantId merchant = payment.merchant();
        String intentId = payment.intentId();
        RiskRules.Velocity velocity = rules.velocity();
        List<Instant> attempts = decisions.cardAttempts(merchant, intentId, payment.cardFingerprint(), now,
                velocity.window(), velocity.maxAttempts() + COUNTED_BEYOND_LIMIT);
        return new RiskFeatures(now, payment.amountMinor(), payment.currency(), payment.cardCountry(),
                payment.ipCountry(), payment.merchantCreatedAt(), attempts,
                history.amounts(merchant, intentId, payment.currency(), now, rules.amountZScore().window()),
                history.refunds(merchant, intentId, now, rules.refundRate().window()));
    }
}
