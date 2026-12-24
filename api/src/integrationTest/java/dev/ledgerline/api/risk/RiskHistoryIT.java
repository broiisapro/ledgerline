package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** The merchant history behind the amount and refund rules, against real PostgreSQL. */
class RiskHistoryIT extends PostgresIT {

    private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");
    private static final Duration WINDOW = Duration.ofDays(30);
    /** The resolution of a PostgreSQL timestamp. */
    private static final Duration TICK = Duration.ofNanos(1_000);
    private static final String JUDGED = "pi_judged";

    @Autowired
    private RiskHistory history;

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
    void amountsAreAveragedOverSucceededPaymentsInTheSameCurrency() {
        succeeded(merchant, 1_000, "CAD", daysAgo(1));
        succeeded(merchant, 2_000, "CAD", daysAgo(2));
        succeeded(merchant, 3_000, "CAD", daysAgo(3));
        succeeded(merchant, 900_000, "JPY", daysAgo(1));
        succeeded(merchant(), 900_000, "CAD", daysAgo(1));
        intent(merchant, 900_000, "CAD", "failed", daysAgo(1));

        assertAmounts(3, "2000", "1000");
    }

    @Test
    void aMerchantWithoutPaymentsHasNoHistory() {
        assertAmounts(0, "0", "0");
        assertEquals(RiskFeatures.RefundHistory.NONE, history.refunds(merchant, JUDGED, NOW, WINDOW));
    }

    @Test
    void onePaymentHasAnAverageButNoSpread() {
        succeeded(merchant, 1_000, "CAD", daysAgo(1));

        assertAmounts(1, "1000", "0");
    }

    @Test
    void aPaymentExactlyOneWindowOldNoLongerCounts() {
        succeeded(merchant, 1_000, "CAD", NOW.minus(WINDOW));
        succeeded(merchant, 5_000, "CAD", NOW.minus(WINDOW).plus(TICK));

        assertAmounts(1, "5000", "0");
        assertEquals(1, history.refunds(merchant, JUDGED, NOW, WINDOW).succeededPayments());
    }

    /** Judging an old payment again must not see what happened after it. */
    @Test
    void whatHappenedAfterTheInstantIsInvisible() {
        succeeded(merchant, 1_000, "CAD", daysAgo(3));
        succeeded(merchant, 9_000, "CAD", NOW.plus(TICK));
        String lateSuccess = intent(merchant, 9_000, "CAD", "succeeded", daysAgo(1));
        transition(lateSuccess, "succeeded", NOW.plus(TICK));
        refund(succeeded(merchant, 1_000, "CAD", daysAgo(2)), "succeeded", NOW.plus(TICK));

        assertAmounts(2, "1000", "0");
        assertEquals(new RiskFeatures.RefundHistory(2, 0), history.refunds(merchant, JUDGED, NOW, WINDOW));
    }

    @Test
    void aPaymentIsNeverPartOfItsOwnHistory() {
        String judged = succeeded(merchant, 1_000, "CAD", NOW);

        assertEquals(0, history.amounts(merchant, judged, CurrencyCode.CAD, NOW, WINDOW).samples());
        assertEquals(0, history.refunds(merchant, judged, NOW, WINDOW).succeededPayments());
    }

    @Test
    void refundsCountPaymentsAcrossCurrenciesOnceEach() {
        succeeded(merchant, 1_000, "CAD", daysAgo(4));
        String refundedTwice = succeeded(merchant, 1_000, "CAD", daysAgo(3));
        refund(refundedTwice, "succeeded", daysAgo(2));
        refund(refundedTwice, "succeeded", daysAgo(1));
        refund(succeeded(merchant, 1_000, "JPY", daysAgo(3)), "succeeded", daysAgo(1));
        String unsettled = succeeded(merchant, 1_000, "CAD", daysAgo(3));
        refund(unsettled, "failed", daysAgo(2));
        refund(unsettled, "pending", daysAgo(1));

        assertEquals(new RiskFeatures.RefundHistory(4, 2), history.refunds(merchant, JUDGED, NOW, WINDOW));
    }

    private void assertAmounts(int samples, String mean, String deviation) {
        RiskFeatures.AmountHistory amounts = history.amounts(merchant, JUDGED, CurrencyCode.CAD, NOW, WINDOW);

        assertEquals(samples, amounts.samples());
        assertEquals(new BigDecimal(mean), whole(amounts.mean()));
        assertEquals(new BigDecimal(deviation), whole(amounts.standardDeviation()));
    }

    private static BigDecimal whole(BigDecimal value) {
        return value.setScale(0, RoundingMode.UNNECESSARY);
    }

    private static Instant daysAgo(int days) {
        return NOW.minus(Duration.ofDays(days));
    }

    private MerchantId merchant() {
        MerchantId id = new MerchantId(ids.next("mch"));
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", id.value(), "risk history");
        return id;
    }

    /** A payment that succeeded the moment it was created. */
    private String succeeded(MerchantId owner, long amount, String currency, Instant createdAt) {
        String id = intent(owner, amount, currency, "succeeded", createdAt);
        transition(id, "succeeded", createdAt);
        return id;
    }

    private String intent(MerchantId owner, long amount, String currency, String status, Instant createdAt) {
        String id = ids.next("pi");
        jdbc.update("""
                INSERT INTO payment_intents (id, merchant_id, amount_minor, currency, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, owner.value(), amount, currency, status, createdAt.atOffset(ZoneOffset.UTC));
        return id;
    }

    private void transition(String intentId, String to, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO payment_intent_transitions
                    (id, payment_intent_id, from_status, to_status, action, actor, occurred_at)
                VALUES (?, ?, 'processing', ?, 'succeed', 'api', ?)
                """, ids.next("pit"), intentId, to, occurredAt.atOffset(ZoneOffset.UTC));
    }

    private void refund(String intentId, String status, Instant createdAt) {
        jdbc.update("""
                INSERT INTO refunds (id, merchant_id, payment_intent_id, amount_minor, currency, status, created_at)
                SELECT ?, merchant_id, id, 100, currency, ?, ? FROM payment_intents WHERE id = ?
                """, ids.next("re"), status, createdAt.atOffset(ZoneOffset.UTC), intentId);
    }
}
