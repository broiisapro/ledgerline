package dev.ledgerline.core;

import java.util.Map;
import java.util.Objects;

/**
 * Request to create an account (FR-1.1): a code, a type, one currency, a name, an optional
 * overdraft limit and metadata. The normal side is derived from the type.
 */
public record NewAccount(String code, AccountType type, CurrencyCode currency, String name,
                         long overdraftLimitMinor, Map<String, String> metadata) {

    public NewAccount {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(name, "name");
        metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
        if (code.isBlank()) {
            throw new IllegalArgumentException("account code must not be blank");
        }
        if (name.isBlank()) {
            throw new IllegalArgumentException("account name must not be blank");
        }
        if (overdraftLimitMinor < 0) {
            throw new IllegalArgumentException("overdraft limit can never be negative: " + overdraftLimitMinor);
        }
    }

    public NewAccount(String code, AccountType type, CurrencyCode currency, String name) {
        this(code, type, currency, name, 0L, Map.of());
    }
}
