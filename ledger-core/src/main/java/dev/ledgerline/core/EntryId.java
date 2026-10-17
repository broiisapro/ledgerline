package dev.ledgerline.core;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Identifier of a journal entry: {@code je_} followed by 26 characters of lowercase Crockford
 * base32 over a UUIDv7 (decision K5).
 */
public record EntryId(String value) {

    private static final Pattern SHAPE = Pattern.compile("je_[0-9a-z]{26}");

    public EntryId {
        Objects.requireNonNull(value, "value");
        if (!SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("entry id must match " + SHAPE.pattern() + ": " + value);
        }
    }

    public static EntryId of(String value) {
        return new EntryId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
