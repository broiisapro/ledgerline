package dev.ledgerline.api.payments.risk;

import java.util.Optional;

/** The stored decisions, for showing on a payment's timeline. */
public interface RiskDecisions {

    /** The latest decision about the merchant's payment, or empty when it was never judged. */
    Optional<RiskDecisionView> forIntent(String merchantId, String intentId);
}
