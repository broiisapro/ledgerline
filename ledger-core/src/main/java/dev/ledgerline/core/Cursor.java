package dev.ledgerline.core;

import java.util.Objects;

/**
 * An opaque forward cursor. Its contents are an implementation detail of the ledger: callers only
 * ever pass back the value they were given, and the api layer decides how it travels on the wire.
 */
public record Cursor(String value) {

    /** Start from the beginning of the result set. */
    public static final Cursor NONE = new Cursor("");

    public Cursor {
        Objects.requireNonNull(value, "value");
    }

    public static Cursor of(String value) {
        return new Cursor(value);
    }

    public boolean isNone() {
        return value.isEmpty();
    }

    @Override
    public String toString() {
        return value;
    }
}
