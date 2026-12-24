package dev.ledgerline.api.risk;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.RISK_DECISIONS;
import static dev.ledgerline.db.jooq.Tables.RISK_LABELS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.fraud.FraudLabel;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code risk_decisions} table. Rows are only ever added: a payment judged again gets a second
 * row, and the newest one counts. The table is also the only record of which card was tried when.
 */
@Component
public class RiskDecisionStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<RiskAssessment.Finding>> FINDINGS = new TypeReference<>() { };

    private final DSLContext dsl;

    public RiskDecisionStore(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    /**
     * Makes everyone else who judges this card at this merchant wait until the current transaction
     * has ended.
     */
    public void lockCard(MerchantId merchant, String cardFingerprint) {
        dsl.execute("select pg_advisory_xact_lock(hashtextextended(?::text, 0))",
                "risk:" + merchant.value() + ":" + cardFingerprint);
    }

    public void save(RiskDecision decision) {
        RiskAssessment assessment = decision.assessment();
        dsl.insertInto(RISK_DECISIONS)
                .set(RISK_DECISIONS.ID, decision.id())
                .set(RISK_DECISIONS.MERCHANT_ID, decision.merchant().value())
                .set(RISK_DECISIONS.INTENT_ID, decision.intentId())
                .set(RISK_DECISIONS.ACTION, assessment.action().name())
                .set(RISK_DECISIONS.SCORE, assessment.score())
                .set(RISK_DECISIONS.REASONS, JSONB.valueOf(JSON.writeValueAsString(assessment.findings())))
                .set(RISK_DECISIONS.RULES_VERSION, decision.rulesVersion())
                .set(RISK_DECISIONS.AMOUNT_MINOR, decision.amountMinor())
                .set(RISK_DECISIONS.CURRENCY, decision.currency().name())
                .set(RISK_DECISIONS.CARD_FINGERPRINT, decision.cardFingerprint())
                .set(RISK_DECISIONS.CARD_COUNTRY, decision.cardCountry())
                .set(RISK_DECISIONS.IP_COUNTRY, decision.ipCountry())
                // PostgreSQL would round the nanoseconds, possibly up and into the future
                .set(RISK_DECISIONS.DECIDED_AT, utc(decision.decidedAt().truncatedTo(ChronoUnit.MICROS)))
                .execute();
    }

    /** The newest decision about a payment this merchant owns. */
    public Optional<RiskDecision> latest(MerchantId merchant, String intentId) {
        return dsl.selectFrom(RISK_DECISIONS)
                .where(RISK_DECISIONS.INTENT_ID.eq(intentId))
                .and(RISK_DECISIONS.MERCHANT_ID.eq(merchant.value()))
                .orderBy(RISK_DECISIONS.DECIDED_AT.desc(), RISK_DECISIONS.ID.desc())
                .limit(1)
                .fetchOptional(RiskDecisionStore::toDecision);
    }

    /** One payment as a backtest needs it: how it was judged, and what it really was if that is known. */
    record Judged(RiskFeatureReader.Payment payment, Instant decidedAt, RiskAssessment.Action action,
                  Optional<FraudLabel> label) {
    }

    /**
     * The merchant's payments judged in a range, each with its newest decision there.
     *
     * @param from  included
     * @param to    not included
     * @param limit how many to read at most
     */
    List<Judged> judgedBetween(MerchantId merchant, Instant from, Instant to, int limit) {
        return dsl.select(RISK_DECISIONS.fields())
                .select(MERCHANTS.CREATED_AT, RISK_LABELS.LABEL)
                .distinctOn(RISK_DECISIONS.INTENT_ID)
                .from(RISK_DECISIONS)
                .join(MERCHANTS).on(MERCHANTS.ID.eq(RISK_DECISIONS.MERCHANT_ID))
                .leftJoin(RISK_LABELS).on(RISK_LABELS.INTENT_ID.eq(RISK_DECISIONS.INTENT_ID))
                .where(RISK_DECISIONS.MERCHANT_ID.eq(merchant.value()))
                .and(RISK_DECISIONS.DECIDED_AT.ge(utc(from)))
                .and(RISK_DECISIONS.DECIDED_AT.lt(utc(to)))
                .orderBy(RISK_DECISIONS.INTENT_ID, RISK_DECISIONS.DECIDED_AT.desc(), RISK_DECISIONS.ID.desc())
                .limit(limit)
                .fetch(RiskDecisionStore::toJudged);
    }

    /**
     * When other payments at this merchant were tried with the same card, newest first. The window's
     * edge is included here; {@link RiskEvaluator} alone decides what counts at the edge.
     *
     * @param judgedIntentId the payment being judged: trying it again is not another attempt
     * @param limit          how many to read at most, so a busy card stays cheap to judge
     */
    public List<Instant> cardAttempts(MerchantId merchant, String judgedIntentId, String cardFingerprint, Instant now,
                                      Duration window, int limit) {
        return dsl.select(RISK_DECISIONS.DECIDED_AT)
                .from(RISK_DECISIONS)
                .where(RISK_DECISIONS.MERCHANT_ID.eq(merchant.value()))
                .and(RISK_DECISIONS.CARD_FINGERPRINT.eq(cardFingerprint))
                .and(RISK_DECISIONS.DECIDED_AT.between(utc(now.minus(window)), utc(now)))
                .and(RISK_DECISIONS.INTENT_ID.ne(judgedIntentId))
                .orderBy(RISK_DECISIONS.DECIDED_AT.desc())
                .limit(limit)
                .fetch(row -> row.value1().toInstant());
    }

    private static Judged toJudged(Record row) {
        RiskFeatureReader.Payment payment = new RiskFeatureReader.Payment(
                new MerchantId(row.get(RISK_DECISIONS.MERCHANT_ID)), row.get(MERCHANTS.CREATED_AT).toInstant(),
                row.get(RISK_DECISIONS.INTENT_ID), row.get(RISK_DECISIONS.AMOUNT_MINOR),
                CurrencyCode.valueOf(row.get(RISK_DECISIONS.CURRENCY)), row.get(RISK_DECISIONS.CARD_FINGERPRINT),
                row.get(RISK_DECISIONS.CARD_COUNTRY), row.get(RISK_DECISIONS.IP_COUNTRY));
        return new Judged(payment, row.get(RISK_DECISIONS.DECIDED_AT).toInstant(),
                RiskAssessment.Action.valueOf(row.get(RISK_DECISIONS.ACTION)),
                Optional.ofNullable(row.get(RISK_LABELS.LABEL)).map(FraudLabel::fromWireName));
    }

    private static RiskDecision toDecision(Record row) {
        RiskAssessment assessment = new RiskAssessment(
                RiskAssessment.Action.valueOf(row.get(RISK_DECISIONS.ACTION)), row.get(RISK_DECISIONS.SCORE),
                JSON.readValue(row.get(RISK_DECISIONS.REASONS).data(), FINDINGS));
        return new RiskDecision(row.get(RISK_DECISIONS.ID), new MerchantId(row.get(RISK_DECISIONS.MERCHANT_ID)),
                row.get(RISK_DECISIONS.INTENT_ID), assessment, row.get(RISK_DECISIONS.RULES_VERSION),
                row.get(RISK_DECISIONS.AMOUNT_MINOR), CurrencyCode.valueOf(row.get(RISK_DECISIONS.CURRENCY)),
                row.get(RISK_DECISIONS.CARD_FINGERPRINT), row.get(RISK_DECISIONS.CARD_COUNTRY),
                row.get(RISK_DECISIONS.IP_COUNTRY), row.get(RISK_DECISIONS.DECIDED_AT).toInstant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
