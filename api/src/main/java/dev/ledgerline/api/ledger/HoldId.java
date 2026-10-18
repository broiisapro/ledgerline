package dev.ledgerline.api.ledger;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Identifier of a hold: {@code hl_} followed by 26 characters of lowercase Crockford base32 over a
 * UUIDv7 (decision K5), the format the contract publishes.
 */
public record HoldId(String value) {

    private static final Pattern SHAPE = Pattern.compile("hl_[0-9a-hjkmnp-tv-z]{26}");

    public HoldId {
        Objects.requireNonNull(value, "value");
        if (!SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("hold id must match " + SHAPE.pattern() + ": " + value);
        }
    }

    public static HoldId of(String value) {
        return new HoldId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
