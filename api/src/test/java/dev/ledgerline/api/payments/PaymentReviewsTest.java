package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The parts of the risk context that are computed: the card's fingerprint and the two countries. */
class PaymentReviewsTest {

    @Test
    void theFingerprintIsTheStartOfTheTokensSha256() {
        // printf pm_test_visa | shasum -a 256
        assertEquals("95cf1847ca1b64fb", PaymentReviews.fingerprint("pm_test_visa"));
    }

    @Test
    void aCountryIsTwoLettersAndCanadaOtherwise() {
        assertEquals("US", PaymentReviews.country(Map.of(PaymentReviews.CARD_COUNTRY, "us"),
                PaymentReviews.CARD_COUNTRY));
        assertEquals("CA", PaymentReviews.country(Map.of(), PaymentReviews.IP_COUNTRY));
        assertEquals("CA", PaymentReviews.country(Map.of(PaymentReviews.IP_COUNTRY, "USA"), PaymentReviews.IP_COUNTRY));
        assertEquals("CA", PaymentReviews.country(Map.of(PaymentReviews.IP_COUNTRY, ""), PaymentReviews.IP_COUNTRY));
    }
}
