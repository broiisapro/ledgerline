package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.RejectionCode;
import org.junit.jupiter.api.Test;

/**
 * The confirm path's ledger-rejection mapping (issue #122): a rejected capture becomes a contract
 * problem response, never the 500 an {@link IllegalStateException} would produce.
 */
class PaymentConfirmationsTest {

    @Test
    void aFundsGuardRejectionBecomesTheContractsInsufficientFundsProblem() {
        PaymentException failure = PaymentConfirmations.ledgerRejection(
                new PostResult.Rejected(RejectionCode.INSUFFICIENT_FUNDS, "below the floor"));

        assertEquals(PaymentException.Kind.INSUFFICIENT_FUNDS, failure.kind());
    }

    @Test
    void everyOtherRejectionBecomesTheContractsInvalidRequestProblem() {
        for (RejectionCode code : RejectionCode.values()) {
            if (code == RejectionCode.INSUFFICIENT_FUNDS) {
                continue;
            }
            PaymentException failure = PaymentConfirmations.ledgerRejection(
                    new PostResult.Rejected(code, "rejected by the " + code + " rule"));

            assertEquals(PaymentException.Kind.INVALID_REQUEST, failure.kind(), code.toString());
            assertTrue(failure.getMessage().contains(code.toString()),
                    "the detail must name the rejection: " + failure.getMessage());
        }
    }
}
