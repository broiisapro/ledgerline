package dev.ledgerline.sim;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.sim.TestCardAllowlist.Behaviour;
import dev.ledgerline.sim.TestCardAllowlist.Card;
import org.junit.jupiter.api.Test;

/**
 * FR-1.11: only the documented tokens and test PANs are accepted, and a payment method is reduced to
 * brand, last four digits and expiry the moment it is recognised.
 */
class TestCardAllowlistTest {

    private final TestCardAllowlist allowlist = TestCardAllowlist.fromClasspath();

    @Test
    void everyDocumentedTokenAndPanIsAccepted() {
        for (String token : new String[] {
                "pm_test_visa", "pm_test_decline_generic", "pm_test_decline_insufficient_funds",
                "pm_test_timeout", "pm_test_dispute"}) {
            assertThat(allowlist.find(token)).as(token).isPresent();
        }
        for (String pan : new String[] {
                "4242424242424242", "4000000000000002", "4000000000009995", "4000000000000259",
                "4000000000000119"}) {
            assertThat(allowlist.find(pan)).as(pan).isPresent();
        }
    }

    @Test
    void tokensCarryTheReducedCardOfTheirEquivalentPan() {
        assertThat(allowlist.find("pm_test_visa").orElseThrow())
                .isEqualTo(new Card("visa", "4242", null, null, Behaviour.SUCCESS, null));
        assertThat(allowlist.find("pm_test_decline_generic").orElseThrow())
                .isEqualTo(new Card("visa", "0002", null, null, Behaviour.DECLINE_GENERIC, "card_declined"));
        assertThat(allowlist.find("pm_test_timeout").orElseThrow().behaviour())
                .isEqualTo(Behaviour.TIMEOUT);
        assertThat(allowlist.find("pm_test_dispute").orElseThrow().behaviour())
                .isEqualTo(Behaviour.DISPUTE_AFTER_SUCCESS);
    }

    @Test
    void panGroupingAndExpiryAreAcceptedAndOnlyTheReducedCardComesBack() {
        Card card = allowlist.find("4242 4242 4242 4242|12|2028|931").orElseThrow();

        assertThat(card.brand()).isEqualTo("visa");
        assertThat(card.last4()).isEqualTo("4242");
        assertThat(card.expMonth()).isEqualTo(12);
        assertThat(card.expYear()).isEqualTo(2028);
        assertThat(card.toString()).doesNotContain("4242424242424242").doesNotContain("931");
    }

    @Test
    void twoDigitExpiryYearsAndDashedPansAreAccepted() {
        Card card = allowlist.find("4000-0000-0000-0002|3|29|123").orElseThrow();

        assertThat(card.last4()).isEqualTo("0002");
        assertThat(card.expMonth()).isEqualTo(3);
        assertThat(card.expYear()).isEqualTo(2029);
    }

    @Test
    void anythingNotInTheAllowlistIsRejected() {
        assertThat(allowlist.find("5555555555554444")).isEmpty();
        assertThat(allowlist.find("pm_test_unknown")).isEmpty();
        assertThat(allowlist.find("4242424242424241")).isEmpty();
        assertThat(allowlist.find("")).isEmpty();
        assertThat(allowlist.find("   ")).isEmpty();
        assertThat(allowlist.find(null)).isEmpty();
        assertThat(allowlist.find("not a card")).isEmpty();
        assertThat(allowlist.find("4242424242424242|13|2028|931")).isEmpty();
        assertThat(allowlist.find("4242424242424242|12|1899|931")).isEmpty();
        assertThat(allowlist.find("4242424242424242|12|2028|abc")).isEmpty();
        assertThat(allowlist.find("4242424242424242|12")).isEmpty();
    }

    @Test
    void theAllowlistFileHasNoRealLookingNumbersBeyondTheDocumentedOnes() {
        assertThat(allowlist.find("4000000000000000")).isEmpty();
        assertThat(allowlist.find("4111111111111111")).isEmpty();
    }
}
