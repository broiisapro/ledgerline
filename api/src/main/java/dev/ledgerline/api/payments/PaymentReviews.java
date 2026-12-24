package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.risk.PaymentContext;
import dev.ledgerline.api.payments.risk.RiskGate;
import dev.ledgerline.api.payments.risk.RiskVerdict;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What happens to a payment the risk check does not simply allow. {@link #assess} asks the
 * {@link RiskGate} before anything is written. A blocked payment fails and a held one waits in
 * {@code processing}; neither has a processor attempt, so nothing is charged and the recovery worker
 * has nothing to look up. {@link #approve} opens the attempt a normal confirmation would have
 * opened, and from there the payment takes the normal way.
 */
@Component
public class PaymentReviews {

    static final String CARD_COUNTRY = "simulated_card_country";
    static final String IP_COUNTRY = "simulated_ip_country";
    private static final String DEFAULT_COUNTRY = "CA";
    private static final int FINGERPRINT_LENGTH = 16;

    private final DSLContext dsl;
    private final Clock clock;
    private final PaymentIntents intents;
    private final PaymentConfirmations confirmations;
    private final MerchantLedgers ledgers;
    private final RiskGate gate;

    public PaymentReviews(DSLContext dsl, Clock clock, PaymentIntents intents, PaymentConfirmations confirmations,
            MerchantLedgers ledgers, RiskGate gate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.confirmations = Objects.requireNonNull(confirmations, "confirmations");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.gate = Objects.requireNonNull(gate, "gate");
    }

    /**
     * Asks the risk gate about a confirmation. Call it outside any transaction. A payment that
     * can't be confirmed, or a card that isn't a test card, is refused here and never judged.
     */
    public RiskVerdict.Action assess(MerchantId merchant, String intentId,
            PaymentConfirmations.ConfirmCommand command) {
        PaymentConfirmations.ValidatedCard card = confirmations.requireCard(command);
        PaymentIntent intent = intents.require(merchant, intentId);
        requireConfirmable(intent);
        String paymentMethod = confirmations.tokenFor(card.brand(), card.last4());
        Instant merchantCreatedAt = dsl.select(MERCHANTS.CREATED_AT)
                .from(MERCHANTS)
                .where(MERCHANTS.ID.eq(merchant.value()))
                .fetchSingle(MERCHANTS.CREATED_AT)
                .toInstant();
        return gate.assess(new PaymentContext(merchant.value(), intentId, intent.amountMinor(), intent.currency(),
                        paymentMethod, fingerprint(paymentMethod), country(intent.metadata(), CARD_COUNTRY),
                        country(intent.metadata(), IP_COUNTRY), merchantCreatedAt,
                        clock.instant().truncatedTo(ChronoUnit.MICROS)))
                .action();
    }

    /** Fails a payment the gate blocked, with the failed event and without a processor call. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent block(MerchantId merchant, String intentId, PaymentConfirmations.ConfirmCommand command) {
        recordCard(merchant, intentId, command);
        PaymentIntent confirmed = intents.transition(intentId, PiAction.CONFIRM, "api", "Confirmation accepted");
        intents.recordRiskFailure(confirmed, "risk_blocked", null);
        return intents.transition(intentId, PiAction.FAIL, "system", "Blocked by the risk check");
    }

    /** Parks a payment the gate wants a person to look at. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent hold(MerchantId merchant, String intentId, PaymentConfirmations.ConfirmCommand command) {
        recordCard(merchant, intentId, command);
        PaymentIntent confirmed = intents.transition(intentId, PiAction.CONFIRM, "api",
                "Held for review by the risk check");
        return intents.recordReview(confirmed, ReviewStatus.PENDING);
    }

    /**
     * Approves a held payment and opens its processor attempt, in a transaction of its own. Empty
     * when it was approved before: the first approval charges it, a repeated one must not.
     */
    public Optional<PaymentConfirmations.ChargeAttempt> approve(MerchantId merchant, String intentId) {
        return ledgers.inRetryingTransaction(() -> {
            PaymentIntent intent = intents.require(merchant, intentId);
            if (intent.reviewStatus() == ReviewStatus.APPROVED) {
                return Optional.empty();
            }
            requirePending(intent);
            intents.recordReview(intent, ReviewStatus.APPROVED);
            return Optional.of(confirmations.openAttempt(merchant, intent,
                    confirmations.tokenFor(intent.pmBrand(), intent.pmLast4())));
        });
    }

    /** Fails a held payment. Rejecting it again changes nothing. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent reject(MerchantId merchant, String intentId) {
        PaymentIntent intent = intents.require(merchant, intentId);
        if (intent.reviewStatus() == ReviewStatus.REJECTED) {
            return intent;
        }
        requirePending(intent);
        intents.recordRiskFailure(intent, "risk_rejected", ReviewStatus.REJECTED);
        return intents.transition(intentId, PiAction.FAIL, "api", "Rejected in review");
    }

    private void recordCard(MerchantId merchant, String intentId, PaymentConfirmations.ConfirmCommand command) {
        requireConfirmable(intents.require(merchant, intentId));
        PaymentConfirmations.ValidatedCard card = confirmations.requireCard(command);
        intents.recordPaymentMethod(intentId, card.brand(), card.last4(), card.expMonth(), card.expYear());
    }

    private static void requireConfirmable(PaymentIntent intent) {
        if (intent.state() != PiState.REQUIRES_PAYMENT_METHOD) {
            throw PaymentException.invalidStateTransition(intent.state(),
                    PaymentIntentStateMachine.allowedActions(intent.state()));
        }
    }

    private static void requirePending(PaymentIntent intent) {
        if (intent.reviewStatus() != ReviewStatus.PENDING) {
            throw PaymentException.notAwaitingReview(intent.state(), intent.reviewStatus());
        }
    }

    static String fingerprint(String paymentMethod) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(paymentMethod.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, FINGERPRINT_LENGTH);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every JRE", impossible);
        }
    }

    /** Merchants write metadata freely, so anything that is not two letters counts as missing. */
    static String country(Map<String, String> metadata, String key) {
        String value = metadata.getOrDefault(key, "");
        return value.matches("[A-Za-z]{2}") ? value.toUpperCase(Locale.ROOT) : DEFAULT_COUNTRY;
    }
}
