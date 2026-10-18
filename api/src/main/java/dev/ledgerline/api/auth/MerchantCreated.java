package dev.ledgerline.api.auth;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.util.List;
import java.util.Objects;

/**
 * A merchant was just provisioned (FR-1.1): its ledger chart of accounts has to be created in the
 * same transaction, before any request can use the merchant.
 */
public record MerchantCreated(MerchantId merchantId, String name, List<CurrencyCode> currencies) {

    public MerchantCreated {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(name, "name");
        currencies = List.copyOf(currencies);
    }
}
