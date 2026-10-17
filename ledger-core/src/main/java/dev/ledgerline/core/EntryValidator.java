package dev.ledgerline.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The ledger's entry rules (FR-1.2): 2 to 100 postings, no zero amounts, every posting's currency
 * equal to its account's currency, and every currency/layer group summing to zero.
 *
 * <p>These are the same rules the database enforces in the deferred constraint trigger, so a
 * request rejected here would also fail at COMMIT if it ever reached the database.
 */
public final class EntryValidator {

    public static final int MIN_POSTINGS = 2;
    public static final int MAX_POSTINGS = 100;

    private EntryValidator() {
    }

    /** Resolves an account's currency; empty when the account does not exist. */
    @FunctionalInterface
    public interface AccountCurrencies {
        Optional<CurrencyCode> currencyOf(AccountId account);
    }

    /** Structural rules only: posting count, zero amounts and per-currency-per-layer balance. */
    public static Optional<PostResult.Rejected> validate(List<PostingRequest> postings) {
        return inspect(postings, null);
    }

    /**
     * All rules, including that each posting's currency equals its account's currency
     * ({@code CURRENCY_MISMATCH}) and that every referenced account exists ({@code UNKNOWN_ACCOUNT}).
     */
    public static Optional<PostResult.Rejected> validate(List<PostingRequest> postings, AccountCurrencies accounts) {
        Objects.requireNonNull(accounts, "accounts");
        return inspect(postings, accounts);
    }

    private static Optional<PostResult.Rejected> inspect(List<PostingRequest> postings, AccountCurrencies accounts) {
        Objects.requireNonNull(postings, "postings");
        if (postings.size() < MIN_POSTINGS || postings.size() > MAX_POSTINGS) {
            return Optional.of(reject(RejectionCode.UNBALANCED,
                    "an entry needs between " + MIN_POSTINGS + " and " + MAX_POSTINGS + " postings, got "
                            + postings.size()));
        }
        for (PostingRequest posting : postings) {
            Objects.requireNonNull(posting, "posting");
            if (posting.amountMinor() == 0) {
                return Optional.of(reject(RejectionCode.ZERO_AMOUNT,
                        "posting on account " + posting.account() + " has a zero amount"));
            }
        }
        if (accounts != null) {
            for (PostingRequest posting : postings) {
                Optional<CurrencyCode> currency = accounts.currencyOf(posting.account());
                if (currency.isEmpty()) {
                    return Optional.of(reject(RejectionCode.UNKNOWN_ACCOUNT,
                            "account " + posting.account() + " does not exist"));
                }
                if (currency.get() != posting.currency()) {
                    return Optional.of(reject(RejectionCode.CURRENCY_MISMATCH,
                            "posting on account " + posting.account() + " is in " + posting.currency()
                                    + " but the account is in " + currency.get()));
                }
            }
        }
        Map<String, Long> sums = new LinkedHashMap<>();
        for (PostingRequest posting : postings) {
            String group = posting.currency() + "/" + posting.layer();
            sums.merge(group, posting.amountMinor(), Math::addExact);
        }
        for (Map.Entry<String, Long> sum : sums.entrySet()) {
            if (sum.getValue() != 0) {
                return Optional.of(reject(RejectionCode.UNBALANCED,
                        "postings in " + sum.getKey() + " sum to " + sum.getValue() + " instead of zero"));
            }
        }
        return Optional.empty();
    }

    private static PostResult.Rejected reject(RejectionCode code, String detail) {
        return new PostResult.Rejected(code, detail);
    }
}
