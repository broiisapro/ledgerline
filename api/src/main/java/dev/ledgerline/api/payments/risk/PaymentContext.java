package dev.ledgerline.api.payments.risk;

import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;

/**
 * What a {@link RiskGate} knows about the payment it judges.
 *
 * @param paymentMethod the test payment method's token; a card number is replaced by the token of
 *     the same card, so no number ever reaches a rule
 * @param cardFingerprint the first 16 hex characters of the token's SHA-256, the same for every
 *     payment with this card
 * @param cardCountry two letters, from the payment's {@code simulated_card_country} metadata
 * @param ipCountry two letters, from the payment's {@code simulated_ip_country} metadata
 */
public record PaymentContext(String merchantId, String intentId, long amountMinor, CurrencyCode currency,
                             String paymentMethod, String cardFingerprint, String cardCountry, String ipCountry,
                             Instant merchantCreatedAt, Instant now) {
}
