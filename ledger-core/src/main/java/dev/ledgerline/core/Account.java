package dev.ledgerline.core;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * A ledger account (FR-1.1). Type and currency are immutable after creation.
 *
 * <p>Accounts belong to a merchant in the API; the core model is tenant-agnostic and the api layer
 * binds the merchant, exactly as the reference ledger does.
 */
public record Account(AccountId id, String code, AccountType type, CurrencyCode currency, String name,
                      long overdraftLimitMinor, Map<String, String> metadata, Instant createdAt) {

    public Account {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdAt, "createdAt");
        metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
        if (overdraftLimitMinor < 0) {
            throw new IllegalArgumentException("overdraft limit can never be negative: " + overdraftLimitMinor);
        }
    }

    public NormalSide normalSide() {
        return type.normalSide();
    }

    public Money overdraftLimit() {
        return new Money(overdraftLimitMinor, currency);
    }
}
