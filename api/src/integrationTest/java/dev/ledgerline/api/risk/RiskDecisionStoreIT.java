package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Stored decisions and the card attempts counted from them, against real PostgreSQL. */
class RiskDecisionStoreIT extends PostgresIT {

    private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");
    private static final Duration WINDOW = Duration.ofSeconds(60);
    /** The resolution of a PostgreSQL timestamp. */
    private static final Duration TICK = Duration.ofNanos(1_000);
    private static final String CARD = "00112233aabbccdd";
    private static final String OTHER_CARD = "ffeeddccbbaa9988";
    private static final RiskAssessment REVIEW = new RiskAssessment(RiskAssessment.Action.REVIEW, 50, List.of(
            new RiskAssessment.Finding("country_mismatch", 50, Map.of("card_country", "US", "ip_country", "CA"),
                    Map.of(), true),
            new RiskAssessment.Finding("velocity_card_fingerprint", 100, Map.of("attempts", 3),
                    Map.of("window_seconds", 60, "max_attempts", 10), false)));
    private static final RiskAssessment BLOCK = new RiskAssessment(RiskAssessment.Action.BLOCK, 100, List.of());

    @Autowired
    private RiskDecisionStore store;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private JdbcTemplate jdbc;

    private MerchantId merchant;

    @BeforeEach
    void newMerchant() {
        merchant = merchant();
    }

    @Test
    void aDecisionComesBackWithEverythingThatExplainsIt() {
        RiskDecision decision = decision(merchant, intent(merchant), CARD, REVIEW, NOW);

        store.save(decision);

        assertEquals(Optional.of(decision), store.latest(merchant, decision.intentId()));
    }

    @Test
    void theNewestDecisionAboutAPaymentCounts() {
        String intent = intent(merchant);
        store.save(decision(merchant, intent, CARD, BLOCK, NOW));
        store.save(decision(merchant, intent, CARD, REVIEW, NOW.minusSeconds(1)));

        assertEquals(RiskAssessment.Action.BLOCK, store.latest(merchant, intent).orElseThrow().assessment().action());
    }

    @Test
    void anotherMerchantsDecisionIsNotFound() {
        RiskDecision decision = decision(merchant, intent(merchant), CARD, REVIEW, NOW);
        store.save(decision);

        assertTrue(store.latest(merchant(), decision.intentId()).isEmpty());
        assertTrue(store.latest(merchant, "pi_unknown").isEmpty());
    }

    @Test
    void attemptsAreThoseWithTheSameCardAtTheSameMerchantInTheWindow() {
        attempt(merchant, CARD, NOW.minusSeconds(10));
        attempt(merchant, CARD, NOW.minusSeconds(30));
        attempt(merchant, OTHER_CARD, NOW.minusSeconds(10));
        attempt(merchant(), CARD, NOW.minusSeconds(10));
        attempt(merchant, CARD, NOW.minus(WINDOW).minus(TICK));
        attempt(merchant, CARD, NOW.plus(TICK));

        assertEquals(List.of(NOW.minusSeconds(10), NOW.minusSeconds(30)), attempts("pi_judged", 100));
    }

    @Test
    void judgingTheSamePaymentAgainIsNotAnotherAttempt() {
        String judged = attempt(merchant, CARD, NOW.minusSeconds(5));

        assertEquals(List.of(), attempts(judged, 100));
    }

    @Test
    void onlyTheNewestAttemptsUpToTheLimitAreRead() {
        for (int second = 1; second <= 5; second++) {
            attempt(merchant, CARD, NOW.minusSeconds(second));
        }

        assertEquals(List.of(NOW.minusSeconds(1), NOW.minusSeconds(2)), attempts("pi_judged", 2));
    }

    /** The query and the rule together: the stored timestamp lands exactly on the window's edge. */
    @Test
    void anAttemptStoredExactlyOneWindowAgoDoesNotCount() {
        attempt(merchant, CARD, NOW.minus(WINDOW));
        RiskRules.Velocity onePerWindow = new RiskRules.Velocity(100, WINDOW, 1);

        RiskAssessment.Finding finding = RiskEvaluator.velocity(onePerWindow, snapshot(attempts("pi_judged", 100)));

        assertEquals(1L, finding.inputs().get("attempts"));
    }

    @Test
    void aDecisionIsNeverStoredLaterThanItWasMade() {
        RiskDecision decision = decision(merchant, intent(merchant), CARD, REVIEW, NOW.plusNanos(1_999));

        store.save(decision);

        assertEquals(NOW.plus(TICK), store.latest(merchant, decision.intentId()).orElseThrow().decidedAt());
    }

    private List<Instant> attempts(String judged, int limit) {
        return store.cardAttempts(merchant, judged, CARD, NOW, WINDOW, limit);
    }

    private static RiskFeatures snapshot(List<Instant> attempts) {
        return new RiskFeatures(NOW, 1_000, CurrencyCode.CAD, "CA", "CA", NOW.minus(Duration.ofDays(365)), attempts,
                RiskFeatures.AmountHistory.NONE, RiskFeatures.RefundHistory.NONE);
    }

    private String attempt(MerchantId owner, String card, Instant at) {
        String intent = intent(owner);
        store.save(decision(owner, intent, card, REVIEW, at));
        return intent;
    }

    private RiskDecision decision(MerchantId owner, String intent, String card, RiskAssessment assessment, Instant at) {
        return new RiskDecision(ids.next("rd"), owner, intent, assessment, "test-1", 1_000, CurrencyCode.CAD, card,
                "US", "CA", at);
    }

    private MerchantId merchant() {
        MerchantId id = new MerchantId(ids.next("mch"));
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", id.value(), "risk decisions");
        return id;
    }

    private String intent(MerchantId owner) {
        String id = ids.next("pi");
        jdbc.update("INSERT INTO payment_intents (id, merchant_id, amount_minor, currency) VALUES (?, ?, 1000, 'CAD')",
                id, owner.value());
        return id;
    }
}
