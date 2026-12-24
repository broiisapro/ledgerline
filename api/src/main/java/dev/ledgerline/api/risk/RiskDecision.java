package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;

/**
 * One stored answer of the risk check, with the payment as it was judged and the version of the
 * rules that judged it.
 *
 * @param cardFingerprint stands in for the card, which is never stored itself
 */
public record RiskDecision(String id, MerchantId merchant, String intentId, RiskAssessment assessment,
                           String rulesVersion, long amountMinor, CurrencyCode currency, String cardFingerprint,
                           String cardCountry, String ipCountry, Instant decidedAt) {
}
