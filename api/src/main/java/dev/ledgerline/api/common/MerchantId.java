package dev.ledgerline.api.common;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Identifier of a merchant: {@code mch_} followed by 26 lowercase Crockford base32 characters
 * (decision K5, and the pattern the contract publishes).
 */
public record MerchantId(String value) {

    private static final Pattern SHAPE = Pattern.compile("mch_[0-9a-hjkmnp-tv-z]{26}");

    public MerchantId {
        Objects.requireNonNull(value, "value");
        if (!SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("merchant id must match " + SHAPE.pattern() + ": " + value);
        }
    }

    public static MerchantId of(String value) {
        return new MerchantId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
