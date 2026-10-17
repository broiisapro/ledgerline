package dev.ledgerline.core;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Identifier of a ledger account: {@code acct_} followed by 26 characters of lowercase Crockford
 * base32 over a UUIDv7 (decision K5). The value object only validates the shape; minting ids is
 * the job of the id generator in the api module.
 */
public record AccountId(String value) {

    private static final Pattern SHAPE = Pattern.compile("acct_[0-9a-z]{26}");

    public AccountId {
        Objects.requireNonNull(value, "value");
        if (!SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("account id must match " + SHAPE.pattern() + ": " + value);
        }
    }

    public static AccountId of(String value) {
        return new AccountId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
