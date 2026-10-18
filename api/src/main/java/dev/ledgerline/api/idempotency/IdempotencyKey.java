package dev.ledgerline.api.idempotency;

/**
 * Validates {@code Idempotency-Key} header values against FR-1.18 and the syntax of
 * draft-ietf-httpapi-idempotency-key-header-07: 1–255 characters, either an RFC 8941
 * {@code sf-string} ({@code "…"} with only {@code \"} and {@code \\} escapes) or a bare
 * {@code sf-token}.
 *
 * <p>The value is stored and compared verbatim, quotes included, so {@code "abc"} and {@code abc}
 * are two different keys rather than one.
 */
public final class IdempotencyKey {

    /** Upper bound from FR-1.18; the header is rejected above it, never truncated. */
    public static final int MAX_LENGTH = 255;

    private static final String TOKEN_FIRST = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz*";
    private static final String TOKEN_REST = TOKEN_FIRST + "0123456789!#$%&'*+-.^_`|~:";

    private IdempotencyKey() {
    }

    /** Returns the header value unchanged when it is a valid key, throws otherwise. */
    public static String validate(String headerValue) {
        if (headerValue == null || headerValue.isEmpty()) {
            throw new InvalidIdempotencyKeyException("the Idempotency-Key header must not be empty");
        }
        if (headerValue.length() > MAX_LENGTH) {
            throw new InvalidIdempotencyKeyException(
                    "the Idempotency-Key header is " + headerValue.length() + " characters; the maximum is "
                            + MAX_LENGTH);
        }
        boolean valid = headerValue.charAt(0) == '"'
                ? isSfString(headerValue)
                : isToken(headerValue);
        if (!valid) {
            throw new InvalidIdempotencyKeyException(
                    "the Idempotency-Key header must be an RFC 8941 sf-string or a bare token");
        }
        return headerValue;
    }

    public static boolean isValid(String headerValue) {
        try {
            validate(headerValue);
            return true;
        } catch (InvalidIdempotencyKeyException invalid) {
            return false;
        }
    }

    private static boolean isSfString(String value) {
        if (value.length() < 2) {
            return false;
        }
        int i = 1;
        while (i < value.length()) {
            char c = value.charAt(i);
            if (c == '"') {
                return i == value.length() - 1;
            }
            if (c == '\\') {
                if (i + 1 >= value.length()) {
                    return false;
                }
                char escaped = value.charAt(i + 1);
                if (escaped != '\\' && escaped != '"') {
                    return false;
                }
                i += 2;
                continue;
            }
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
            i++;
        }
        return false;
    }

    private static boolean isToken(String value) {
        if (TOKEN_FIRST.indexOf(value.charAt(0)) < 0) {
            return false;
        }
        for (int i = 1; i < value.length(); i++) {
            if (TOKEN_REST.indexOf(value.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }
}
