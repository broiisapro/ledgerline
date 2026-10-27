package dev.ledgerline.api.idempotency;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The canonicalisation rules of FR-1.18: sorted keys, no insignificant whitespace, numbers at their
 * exact value. A client that reorders keys or respaces its JSON must still find its stored response;
 * a client that changes the body, the path or the version must not.
 */
class RequestFingerprintTest {

    @Test
    void keyOrderDoesNotChangeTheFingerprint() {
        assertEquals(fingerprint("{\"a\":1,\"b\":2}"), fingerprint("{\"b\":2,\"a\":1}"));
    }

    @Test
    void insignificantWhitespaceDoesNotChangeTheFingerprint() {
        String compact = "{\"a\":1,\"b\":[1,2],\"c\":\"x\"}";
        String pretty = """
                {
                  "a": 1,
                  "b": [ 1, 2 ],
                  "c": "x"
                }
                """;
        assertEquals(fingerprint(compact), fingerprint(pretty));
    }

    @Test
    void nestedObjectsAreCanonicalisedRecursively() {
        assertEquals(fingerprint("{\"outer\":{\"b\":1,\"a\":{\"d\":2,\"c\":3}}}"),
                fingerprint("{ \"outer\" : { \"a\" : { \"c\" : 3, \"d\" : 2 }, \"b\" : 1 } }"));
    }

    @Test
    void arrayOrderIsSignificant() {
        assertNotEquals(fingerprint("{\"items\":[1,2]}"), fingerprint("{\"items\":[2,1]}"));
    }

    @Test
    void numbersKeepTheirExactValue() {
        // 2^53 + 1 is not representable as a double; a fingerprint that parsed through one would
        // call these two bodies the same request
        assertNotEquals(fingerprint("{\"amount_minor\":9007199254740993}"),
                fingerprint("{\"amount_minor\":9007199254740992}"));
        assertNotEquals(fingerprint("{\"n\":0.1}"), fingerprint("{\"n\":0.10000000000000001}"));
    }

    @Test
    void trailingZerosInDecimalsAreInsignificant() {
        assertEquals(fingerprint("{\"rate\":0.10}"), fingerprint("{\"rate\":0.1}"));
        assertEquals(fingerprint("{\"rate\":100.0}"), fingerprint("{\"rate\":100}"));
    }

    @Test
    void methodPathAndVersionEachChangeTheFingerprint() {
        byte[] body = bytes("{}");
        String base = RequestFingerprint.of("POST", "/v1/ledger/transfers", "2027-02-01", body);
        assertNotEquals(base, RequestFingerprint.of("PUT", "/v1/ledger/transfers", "2027-02-01", body));
        assertNotEquals(base, RequestFingerprint.of("POST", "/v1/ledger/transfers/", "2027-02-01", body));
        assertNotEquals(base, RequestFingerprint.of("POST", "/v1/ledger/transfers", "2026-11-01", body));
    }

    @Test
    void aMissingVersionFingerprintsAsTheEmptyVersion() {
        byte[] body = bytes("{}");
        assertEquals(RequestFingerprint.of("POST", "/v1/ledger/transfers", null, body),
                RequestFingerprint.of("POST", "/v1/ledger/transfers", "", body));
    }

    @Test
    void anAbsentBodyIsNotAnEmptyJsonObject() {
        assertNotEquals(fingerprint("{}"), RequestFingerprint.of("POST", "/v1/x", null, new byte[0]));
    }

    @Test
    void blankAndWhitespaceOnlyBodiesAreTheSameAsAnAbsentBody() {
        String absent = RequestFingerprint.of("POST", "/v1/ledger/transfers", "2027-02-01", new byte[0]);
        assertEquals(absent, fingerprint(""));
        assertEquals(absent, fingerprint("\n"));
        assertEquals(absent, fingerprint("  "));
        assertEquals(absent, fingerprint("\r\n\t"));
    }

    @Test
    void aBodyThatIsNotJsonIsHashedVerbatim() {
        assertEquals(fingerprint("not json at all"), fingerprint("not json at all"));
        assertNotEquals(fingerprint("not json at all"), fingerprint("not json at all "));
    }

    @Test
    void stringsAreEscapedConsistently() {
        // the escaped and the decoded rendering of the same string are the same request
        assertEquals(fingerprint("{\"note\":\"a\\nb\"}"), fingerprint("{\"note\":\"a\\u000ab\"}"));
        assertNotEquals(fingerprint("{\"note\":\"a\\nb\"}"), fingerprint("{\"note\":\"a b\"}"));
    }

    @Test
    void theFingerprintIsLowercaseHexSha256() {
        String fingerprint = fingerprint("{}");

        assertTrue(fingerprint.matches("[0-9a-f]{64}"), fingerprint);
    }

    private static String fingerprint(String json) {
        return RequestFingerprint.of("POST", "/v1/ledger/transfers", "2027-02-01", bytes(json));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(UTF_8);
    }
}
