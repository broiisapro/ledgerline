package dev.ledgerline.core;

import java.util.Objects;

/**
 * One leg of an entry to be posted: a signed amount (debit positive) on one account in one layer.
 */
public record PostingRequest(AccountId account, long amountMinor, CurrencyCode currency, Layer layer) {

    public PostingRequest {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(layer, "layer");
    }
}
