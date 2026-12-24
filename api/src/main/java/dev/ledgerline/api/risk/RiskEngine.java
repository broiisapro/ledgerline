package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.payments.risk.PaymentContext;
import dev.ledgerline.api.payments.risk.RiskGate;
import dev.ledgerline.api.payments.risk.RiskVerdict;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Judges a payment with the active rules and stores the decision with everything it was based on.
 *
 * <p>Attempts with one card at one merchant are judged one after the other, each at a time read
 * after the one before it was stored. A burst usually arrives in parallel, and without that order
 * its attempts would all look up the card before any of them had been written down.
 */
class RiskEngine implements RiskGate {

    private final RiskRules rules;
    private final RiskFeatureReader features;
    private final RiskDecisionStore decisions;
    private final TransactionTemplate transaction;
    private final IdGenerator ids;
    private final Clock clock;

    RiskEngine(RiskRules rules, RiskFeatureReader features, RiskDecisionStore decisions,
               PlatformTransactionManager transactions, IdGenerator ids, Clock clock) {
        this.rules = Objects.requireNonNull(rules, "rules");
        this.features = Objects.requireNonNull(features, "features");
        this.decisions = Objects.requireNonNull(decisions, "decisions");
        // not the application's shared template: under the serializable ledger strategy the data would
        // be fixed before the wait for the card, and the attempt waited for would stay invisible
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public RiskVerdict assess(PaymentContext context) {
        RiskDecision decision = transaction.execute(status -> decide(context));
        RiskAssessment assessment = decision.assessment();
        return new RiskVerdict(RiskVerdict.Action.valueOf(assessment.action().name()), assessment.score(),
                StoredRiskDecisions.reasons(assessment), decision.id());
    }

    private RiskDecision decide(PaymentContext context) {
        MerchantId merchant = new MerchantId(context.merchantId());
        decisions.lockCard(merchant, context.cardFingerprint());
        // read under the lock, because the context's own time was taken before the wait
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        RiskFeatureReader.Payment payment = new RiskFeatureReader.Payment(merchant, context.merchantCreatedAt(),
                context.intentId(), context.amountMinor(), context.currency(), context.cardFingerprint(),
                context.cardCountry(), context.ipCountry());
        RiskDecision decision = new RiskDecision(ids.next("rd"), merchant, context.intentId(),
                RiskEvaluator.evaluate(rules, features.read(rules, payment, now)), rules.version(),
                context.amountMinor(), context.currency(), context.cardFingerprint(), context.cardCountry(),
                context.ipCountry(), now);
        decisions.save(decision);
        return decision;
    }
}
