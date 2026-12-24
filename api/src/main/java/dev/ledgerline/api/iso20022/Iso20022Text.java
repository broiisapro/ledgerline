package dev.ledgerline.api.iso20022;

/** Makes free text, such as a merchant's name, safe to put in a bank message. */
final class Iso20022Text {

    private Iso20022Text() {
    }

    /**
     * The text with control characters and characters XML can't carry replaced by spaces, trimmed and
     * cut to {@code maxLength} characters, or {@code fallback} if nothing is left. The length counts
     * whole characters, as the schema does, so an emoji is never cut in half.
     */
    static String clean(String text, int maxLength, String fallback) {
        if (text == null) {
            return fallback;
        }
        String cleaned = text.codePoints().map(point -> allowed(point) ? point : ' ')
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString().strip();
        if (cleaned.codePointCount(0, cleaned.length()) > maxLength) {
            cleaned = cleaned.substring(0, cleaned.offsetByCodePoints(0, maxLength)).strip();
        }
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static boolean allowed(int point) {
        return !Character.isISOControl(point) && Character.getType(point) != Character.SURROGATE
                && point != 0xFFFE && point != 0xFFFF;
    }
}
