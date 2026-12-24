package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.sim.fraud.FraudLabel;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Tries rules on a merchant's past payments. Every payment is judged again as of the moment it was
 * judged at the time, and the outcome is compared with that decision and with the payment's label.
 *
 * <p>The history stays as it happened: a payment that was charged still counts as charged, also when
 * the tried rules would have blocked it.
 *
 * <p>Nothing is written. The database enforces that, because everything runs in one read-only
 * transaction, which also sees one state of the data from the first payment to the last.
 */
@Component
public class RiskBacktest {

    /**
     * Most payments one backtest judges. 500 took two seconds on a laptop, and a request has to be
     * done before the 30 seconds are over for which it holds its idempotency key.
     */
    public static final int MAX_PAYMENTS = 2_000;

    private static final int RATIO_SCALE = 4;

    private final RiskDecisionStore decisions;
    private final RiskFeatureReader features;
    private final TransactionTemplate readOnly;

    public RiskBacktest(RiskDecisionStore decisions, RiskFeatureReader features,
                        PlatformTransactionManager transactions) {
        this.decisions = Objects.requireNonNull(decisions, "decisions");
        this.features = Objects.requireNonNull(features, "features");
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
        this.readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /**
     * What the tried rules would have done.
     *
     * @param changed   payments they decide differently
     * @param byAction  payments by their new action, with every action present
     * @param precision share of held and blocked payments with a label that were fraud, or null
     *                  when there is none
     * @param recall    share of fraud that was held or blocked, or null when there is none
     */
    public record Result(int evaluated, int changed, Map<RiskAssessment.Action, Integer> byAction,
                         BigDecimal precision, BigDecimal recall) {
    }

    /** One payment's decision under the tried rules, beside its old one and its label. */
    record Outcome(RiskAssessment.Action before, RiskAssessment.Action after, Optional<FraudLabel> label) {
    }

    /**
     * @param from included
     * @param to   not included
     * @throws IllegalArgumentException when the range is empty or holds more than {@link #MAX_PAYMENTS}
     */
    public Result run(MerchantId merchant, RiskRules rules, Instant from, Instant to) {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("`from` must be before `to`.");
        }
        return readOnly.execute(status -> {
            List<RiskDecisionStore.Judged> judged = decisions.judgedBetween(merchant, from, to, MAX_PAYMENTS + 1);
            if (judged.size() > MAX_PAYMENTS) {
                throw new IllegalArgumentException("The range holds more than " + MAX_PAYMENTS
                        + " payments; choose a shorter one.");
            }
            return summarize(judged.stream()
                    .map(payment -> new Outcome(payment.action(), judge(rules, payment), payment.label()))
                    .toList());
        });
    }

    private RiskAssessment.Action judge(RiskRules rules, RiskDecisionStore.Judged judged) {
        return RiskEvaluator.evaluate(rules, features.read(rules, judged.payment(), judged.decidedAt())).action();
    }

    static Result summarize(List<Outcome> outcomes) {
        Map<RiskAssessment.Action, Integer> byAction = new EnumMap<>(RiskAssessment.Action.class);
        for (RiskAssessment.Action action : RiskAssessment.Action.values()) {
            byAction.put(action, 0);
        }
        int changed = 0;
        int fraud = 0;
        int stopped = 0;
        int stoppedFraud = 0;
        for (Outcome outcome : outcomes) {
            byAction.merge(outcome.after(), 1, Integer::sum);
            changed += outcome.before() == outcome.after() ? 0 : 1;
            if (outcome.label().isEmpty()) {
                continue;
            }
            boolean isFraud = outcome.label().get().isFraud();
            boolean isStopped = outcome.after() != RiskAssessment.Action.ALLOW;
            fraud += isFraud ? 1 : 0;
            stopped += isStopped ? 1 : 0;
            stoppedFraud += isFraud && isStopped ? 1 : 0;
        }
        return new Result(outcomes.size(), changed, byAction, share(stoppedFraud, stopped),
                share(stoppedFraud, fraud));
    }

    private static BigDecimal share(int part, int whole) {
        return whole == 0 ? null
                : BigDecimal.valueOf(part).divide(BigDecimal.valueOf(whole), RATIO_SCALE, RoundingMode.HALF_UP);
    }
}
