package dev.ledgerline.api.idempotency;

/**
 * Validates {@code Idempotency-Key} header values against the length limit and the syntax of
 * draft-ietf-httpapi-idempotency-key-header-07: 1–255 characters, either an RFC 8941
 * {@code sf-string} ({@code "…"} with only {@code \"} and {@code \\} escapes) or a bare key.
 *
 * <p>A bare key is an {@code sf-token}, or any mix of letters, digits, {@code -}, {@code _},
 * {@code .} and {@code :}. A token may not start with a digit, but many clients send bare UUIDs.
 *
 * <p>{@code "abc"} and {@code abc} are the same key. It is stored without the quotes; a quoted key
 * that could not be sent bare keeps them.
 */
public final class IdempotencyKey {

    /** Upper bound; the header is rejected above it, never truncated. */
    public static final int MAX_LENGTH = 255;

    private static final String SIMPLE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.:";
    private static final String TOKEN_FIRST = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz*";
    private static final String TOKEN_REST = TOKEN_FIRST + "0123456789!#$%&'*+-.^_`|~:";

    private IdempotencyKey() {
    }

    /** Returns the key to store and compare when the header value is valid, throws otherwise. */
    public static String validate(String headerValue) {
        if (headerValue == null || headerValue.isEmpty()) {
            throw new InvalidIdempotencyKeyException("the Idempotency-Key header must not be empty");
        }
        if (headerValue.length() > MAX_LENGTH) {
            throw new InvalidIdempotencyKeyException(
                    "the Idempotency-Key header is " + headerValue.length() + " characters; the maximum is "
                            + MAX_LENGTH);
        }
        if (isBareKey(headerValue)) {
            return headerValue;
        }
        if (!isSfString(headerValue)) {
            throw new InvalidIdempotencyKeyException(
                    "the Idempotency-Key header must be an RFC 8941 sf-string or a bare token");
        }
        String unquoted = headerValue.substring(1, headerValue.length() - 1);
        return isBareKey(unquoted) ? unquoted : headerValue;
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
        if (value.length() < 2 || value.charAt(0) != '"') {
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

    private static boolean isBareKey(String value) {
        return !value.isEmpty() && (consistsOf(SIMPLE, value)
                || TOKEN_FIRST.indexOf(value.charAt(0)) >= 0 && consistsOf(TOKEN_REST, value));
    }

    private static boolean consistsOf(String allowed, String value) {
        return value.chars().allMatch(c -> allowed.indexOf(c) >= 0);
    }
}
