package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.risk.RiskAssessment.Action;
import dev.ledgerline.api.risk.RiskBacktest.Outcome;
import dev.ledgerline.sim.fraud.FraudLabel;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/** How a backtest counts. */
class RiskBacktestTest {

    @Test
    void countsChangesActionsAndHowWellFraudWasFound() {
        RiskBacktest.Result result = RiskBacktest.summarize(List.of(
                outcome(Action.ALLOW, Action.BLOCK, FraudLabel.CARD_TESTING),
                outcome(Action.REVIEW, Action.REVIEW, FraudLabel.COUNTRY_MISMATCH),
                outcome(Action.BLOCK, Action.REVIEW, FraudLabel.NORMAL),
                outcome(Action.ALLOW, Action.ALLOW, FraudLabel.REFUND_ABUSE),
                outcome(Action.ALLOW, Action.ALLOW, FraudLabel.REFUND_ABUSE),
                outcome(Action.ALLOW, Action.ALLOW, FraudLabel.NORMAL)));

        assertEquals(6, result.evaluated());
        assertEquals(2, result.changed());
        assertEquals(Map.of(Action.ALLOW, 3, Action.REVIEW, 2, Action.BLOCK, 1), result.byAction());
        assertEquals(new BigDecimal("0.6667"), result.precision(), "2 of the 3 stopped payments were fraud");
        assertEquals(new BigDecimal("0.5000"), result.recall(), "2 of the 4 frauds were stopped");
    }

    @Test
    void paymentsWithoutALabelCountNeitherForNorAgainstTheRules() {
        RiskBacktest.Result result = RiskBacktest.summarize(List.of(
                outcome(Action.ALLOW, Action.BLOCK, FraudLabel.CARD_TESTING),
                new Outcome(Action.ALLOW, Action.BLOCK, Optional.empty())));

        assertEquals(2, result.evaluated());
        assertEquals(0, BigDecimal.ONE.compareTo(result.precision()));
        assertEquals(0, BigDecimal.ONE.compareTo(result.recall()));
    }

    @Test
    void thereIsNoShareOfNothing() {
        RiskBacktest.Result empty = RiskBacktest.summarize(List.of());
        assertEquals(Map.of(Action.ALLOW, 0, Action.REVIEW, 0, Action.BLOCK, 0), empty.byAction());
        assertNull(empty.precision());
        assertNull(empty.recall());

        RiskBacktest.Result nothingStopped = RiskBacktest.summarize(List.of(
                outcome(Action.ALLOW, Action.ALLOW, FraudLabel.CARD_TESTING)));
        assertNull(nothingStopped.precision());
        assertEquals(0, BigDecimal.ZERO.compareTo(nothingStopped.recall()));
    }

    @Test
    void aRangeWithTooManyPaymentsIsRefusedInsteadOfCutShort() {
        MerchantId merchant = new MerchantId("mch_8c2v5n7m9q1w3x4z6t8r0p2k5h");
        Instant from = RiskFixtures.NOW;
        Instant to = from.plusSeconds(60);
        RiskDecisionStore decisions = mock(RiskDecisionStore.class);
        when(decisions.judgedBetween(merchant, from, to, RiskBacktest.MAX_PAYMENTS + 1))
                .thenReturn(Collections.nCopies(RiskBacktest.MAX_PAYMENTS + 1, null));
        RiskBacktest backtest = new RiskBacktest(decisions, mock(RiskFeatureReader.class),
                mock(PlatformTransactionManager.class));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> backtest.run(merchant, RiskFixtures.shippedRules(), from, to));
        assertTrue(refused.getMessage().contains("2000"), refused.getMessage());
    }

    private static Outcome outcome(Action before, Action after, FraudLabel label) {
        return new Outcome(before, after, Optional.of(label));
    }
}
