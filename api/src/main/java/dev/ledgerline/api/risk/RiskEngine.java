package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.payments.risk.PaymentContext;
import dev.ledgerline.api.payments.risk.RiskGate;
import dev.ledgerline.api.payments.risk.RiskVerdict;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/**
 * Judges a payment with the active rules and stores the decision with everything it was based on.
 *
 * <p>Attempts with one card at one merchant are judged one after the other, each at a time read
 * after the one before it was stored. A burst usually arrives in parallel, and without that order
 * its attempts would all look up the card before any of them had been written down.
 */
class RiskEngine implements RiskGate {

    /**
     * How many attempts beyond the limit are still counted, so a decision says how large a burst was
     * while one card can't make the check slow.
     */
    private static final int COUNTED_BEYOND_LIMIT = 1_000;

    private final RiskRules rules;
    private final RiskHistory history;
    private final RiskDecisionStore decisions;
    private final TransactionHelper transactions;
    private final IdGenerator ids;
    private final Clock clock;

    RiskEngine(RiskRules rules, RiskHistory history, RiskDecisionStore decisions, TransactionHelper transactions,
               IdGenerator ids, Clock clock) {
        this.rules = Objects.requireNonNull(rules, "rules");
        this.history = Objects.requireNonNull(history, "history");
        this.decisions = Objects.requireNonNull(decisions, "decisions");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public RiskVerdict assess(PaymentContext context) {
        RiskDecision decision = transactions.inTransaction(() -> decide(context));
        RiskAssessment assessment = decision.assessment();
        return new RiskVerdict(RiskVerdict.Action.valueOf(assessment.action().name()), assessment.score(),
                StoredRiskDecisions.reasons(assessment), decision.id());
    }

    private RiskDecision decide(PaymentContext context) {
        MerchantId merchant = new MerchantId(context.merchantId());
        decisions.lockCard(merchant, context.cardFingerprint());
        // read under the lock, because the context's own time was taken before the wait
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        RiskDecision decision = new RiskDecision(ids.next("rd"), merchant, context.intentId(),
                RiskEvaluator.evaluate(rules, features(merchant, context, now)), rules.version(),
                context.amountMinor(), context.currency(), context.cardFingerprint(), context.cardCountry(),
                context.ipCountry(), now);
        decisions.save(decision);
        return decision;
    }

    private RiskFeatures features(MerchantId merchant, PaymentContext context, Instant now) {
        String intentId = context.intentId();
        RiskRules.Velocity velocity = rules.velocity();
        List<Instant> attempts = decisions.cardAttempts(merchant, intentId, context.cardFingerprint(), now,
                velocity.window(), velocity.maxAttempts() + COUNTED_BEYOND_LIMIT);
        return new RiskFeatures(now, context.amountMinor(), context.currency(), context.cardCountry(),
                context.ipCountry(), context.merchantCreatedAt(), attempts,
                history.amounts(merchant, intentId, context.currency(), now, rules.amountZScore().window()),
                history.refunds(merchant, intentId, now, rules.refundRate().window()));
    }
}
