package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.fixtures.LedgerFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** FR-1.2: the entry rules, applied to the request before anything is stored. */
class EntryValidatorTest {

    private static final AccountId CASH = LedgerFixtures.accountId(1);
    private static final AccountId REVENUE = LedgerFixtures.accountId(2);
    private static final AccountId USD_CASH = LedgerFixtures.accountId(3);

    private static final EntryValidator.AccountCurrencies CURRENCIES = account -> {
        if (account.equals(CASH) || account.equals(REVENUE)) {
            return Optional.of(CurrencyCode.CAD);
        }
        if (account.equals(USD_CASH)) {
            return Optional.of(CurrencyCode.USD);
        }
        return Optional.empty();
    };

    @Test
    void acceptsABalancedEntry() {
        List<PostingRequest> postings = List.of(
                posting(CASH, 250, Layer.POSTED),
                posting(REVENUE, -250, Layer.POSTED));

        assertTrue(EntryValidator.validate(postings).isEmpty());
        assertTrue(EntryValidator.validate(postings, CURRENCIES).isEmpty());
    }

    @Test
    void needsBetweenTwoAndOneHundredPostings() {
        assertEquals(RejectionCode.UNBALANCED, codeOf(List.of(posting(CASH, 100, Layer.POSTED))));
        assertEquals(RejectionCode.UNBALANCED, codeOf(List.of(posting(CASH, 100, Layer.POSTED))));
        PostResult.Rejected tooMany = EntryValidator.validate(manyPostings(101)).orElseThrow();
        assertEquals(RejectionCode.UNBALANCED, tooMany.code());
        assertTrue(tooMany.detail().contains("between 2 and 100"), tooMany.detail());
    }

    @Test
    void rejectsZeroAmounts() {
        List<PostingRequest> postings = List.of(
                posting(CASH, 0, Layer.POSTED),
                posting(REVENUE, 0, Layer.POSTED));
        assertEquals(RejectionCode.ZERO_AMOUNT, codeOf(postings));
    }

    @Test
    void rejectsAGroupThatDoesNotSumToZero() {
        assertEquals(RejectionCode.UNBALANCED, codeOf(List.of(
                posting(CASH, 100, Layer.POSTED),
                posting(REVENUE, -50, Layer.POSTED))));
    }

    @Test
    void rejectsDifferentCurrenciesThatDoNotSumToZeroIndividually() {
        // Each currency must balance on its own, even though the amounts cancel across currencies.
        assertEquals(RejectionCode.UNBALANCED, codeOf(List.of(
                new PostingRequest(CASH, 100, CurrencyCode.CAD, Layer.POSTED),
                new PostingRequest(USD_CASH, -100, CurrencyCode.USD, Layer.POSTED))));
    }

    @Test
    void eachLayerMustBalanceOnItsOwn() {
        assertEquals(RejectionCode.UNBALANCED, codeOf(List.of(
                posting(CASH, 100, Layer.POSTED),
                posting(REVENUE, -100, Layer.PENDING))));
    }

    @Test
    void allowsTheSameAccountOnBothSidesOfDifferentLayers() {
        assertTrue(EntryValidator.validate(List.of(
                posting(CASH, 100, Layer.POSTED),
                posting(REVENUE, -100, Layer.POSTED),
                posting(CASH, 50, Layer.PENDING),
                posting(REVENUE, -50, Layer.PENDING)), CURRENCIES).isEmpty());
    }

    @Test
    void rejectsAPostingInACurrencyTheAccountDoesNotHold() {
        List<PostingRequest> postings = List.of(
                posting(CASH, 100, Layer.POSTED),
                new PostingRequest(USD_CASH, -100, CurrencyCode.CAD, Layer.POSTED));
        assertEquals(RejectionCode.CURRENCY_MISMATCH, codeOf(postings));
    }

    @Test
    void rejectsAnAccountThatDoesNotExist() {
        List<PostingRequest> postings = List.of(
                posting(CASH, 100, Layer.POSTED),
                new PostingRequest(LedgerFixtures.accountId(99), -100, CurrencyCode.CAD, Layer.POSTED));
        assertEquals(RejectionCode.UNKNOWN_ACCOUNT, codeOf(postings));
    }

    @Test
    void structuralChecksDoNotNeedAccounts() {
        List<PostingRequest> postings = List.of(
                posting(CASH, 100, Layer.POSTED),
                posting(REVENUE, -100, Layer.POSTED));
        assertTrue(EntryValidator.validate(postings).isEmpty());
    }

    @Test
    void reportsWhichGroupIsUnbalanced() {
        PostResult.Rejected rejected = EntryValidator.validate(List.of(
                        posting(CASH, 100, Layer.PENDING),
                        posting(REVENUE, -50, Layer.PENDING)))
                .orElseThrow();
        assertTrue(rejected.detail().contains("CAD/PENDING"), rejected.detail());
        assertTrue(rejected.detail().contains("50"), rejected.detail());
    }

    private static PostingRequest posting(AccountId account, long amount, Layer layer) {
        return new PostingRequest(account, amount, CurrencyCode.CAD, layer);
    }

    private static List<PostingRequest> manyPostings(int count) {
        List<PostingRequest> postings = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            postings.add(posting(CASH, i % 2 == 0 ? 1 : -1, Layer.POSTED));
        }
        return postings;
    }

    private static RejectionCode codeOf(List<PostingRequest> postings) {
        return EntryValidator.validate(postings, CURRENCIES).orElseThrow().code();
    }
}
