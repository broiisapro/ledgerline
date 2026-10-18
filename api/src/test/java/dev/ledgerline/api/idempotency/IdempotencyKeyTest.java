package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The key grammar of FR-1.18 and draft-ietf-httpapi-idempotency-key-header-07: a bare RFC 8941
 * token or an {@code sf-string}, 1–255 characters, nothing else.
 */
class IdempotencyKeyTest {

    @Test
    void bareTokensAreAccepted() {
        assertEquals("abc", IdempotencyKey.validate("abc"));
        assertEquals("*", IdempotencyKey.validate("*"));
        assertEquals("Idem-123_ok:yes", IdempotencyKey.validate("Idem-123_ok:yes"));
        assertEquals("a".repeat(255), IdempotencyKey.validate("a".repeat(255)));
    }

    @Test
    void sfStringsAreAccepted() {
        assertEquals("\"hello world\"", IdempotencyKey.validate("\"hello world\""));
        assertEquals("\"\"", IdempotencyKey.validate("\"\""));
        assertEquals("\"a\\\"b\"", IdempotencyKey.validate("\"a\\\"b\""));
        assertEquals("\"a\\\\b\"", IdempotencyKey.validate("\"a\\\\b\""));
    }

    @Test
    void quotedAndBareFormsAreDifferentKeys() {
        assertEquals("abc", IdempotencyKey.validate("abc"));
        assertEquals("\"abc\"", IdempotencyKey.validate("\"abc\""));
    }

    @Test
    void anEmptyOrMissingKeyIsRejected() {
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate(null));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate(""));
    }

    @Test
    void moreThan255CharactersIsRejected() {
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("a".repeat(256)));
    }

    @Test
    void aTokenCannotStartWithADigitOrContainSpaces() {
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("9lives"));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("a b"));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("abc/def"));
    }

    @Test
    void aMalformedSfStringIsRejected() {
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("\"abc"));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("\"a\\nb\""));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("\"a\u0001b\""));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("\"a\"b\""));
    }

    @Test
    void isValidIsTheNonThrowingForm() {
        assertTrue(IdempotencyKey.isValid("abc"));
        assertFalse(IdempotencyKey.isValid(null));
        assertFalse(IdempotencyKey.isValid("a b"));
    }
}
