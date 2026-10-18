package dev.ledgerline.api.ledger;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Identifier of an FX quote: {@code fxq_} followed by 26 characters of lowercase Crockford base32
 * over a UUIDv7 (decision K5), the format the contract publishes.
 */
public record FxQuoteId(String value) {

    private static final Pattern SHAPE = Pattern.compile("fxq_[0-9a-hjkmnp-tv-z]{26}");

    public FxQuoteId {
        Objects.requireNonNull(value, "value");
        if (!SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("fx quote id must match " + SHAPE.pattern() + ": " + value);
        }
    }

    public static FxQuoteId of(String value) {
        return new FxQuoteId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
