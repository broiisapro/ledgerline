package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The key grammar of draft-ietf-httpapi-idempotency-key-header-07, a bare RFC 8941 token or an
 * {@code sf-string} of 1–255 characters, and bare keys such as UUIDs that start with a digit.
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

    @ParameterizedTest
    @ValueSource(strings = {
        "3f2b8a10-5c1e-4d7a-9b60-0c2d4e6f8a1b", "af2b8a10-5c1e-4d7a-9b60-0c2d4e6f8a1b",
        "AF2B8A10-5C1E-4D7A-9B60-0C2D4E6F8A1B", "0", "-a", "_a", ".a", ":a", "2026-12-24T12:00:00.5"})
    void aBareKeyMayStartWithAnyOfItsCharacters(String key) {
        assertEquals(key, IdempotencyKey.validate(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "3f2b8a10-5c1e-4d7a-9b60-0c2d4e6f8a1b", "*", "a*b", ":a"})
    void theQuotedAndTheBareFormAreTheSameKey(String key) {
        assertEquals(key, IdempotencyKey.validate(key));
        assertEquals(key, IdempotencyKey.validate('"' + key + '"'));
    }

    @Test
    void aQuotedKeyThatCouldNotBeBareKeepsItsQuotes() {
        for (String key : List.of("\"9*\"", "\"a/b\"", "\"a b\"", "\"\\\"a\\\"\"")) {
            assertEquals(key, IdempotencyKey.validate(key));
        }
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
    void otherCharactersNeedQuotes() {
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("9*"));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("!a"));
        assertThrows(InvalidIdempotencyKeyException.class, () -> IdempotencyKey.validate("caf\u00e9"));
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
