package dev.ledgerline.api.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The request fingerprint of FR-1.18: SHA-256 over the HTTP method, the path, the
 * {@code Ledgerline-Version} and the canonical JSON body.
 *
 * <p>Canonical JSON means sorted object keys, no insignificant whitespace and numbers kept at their
 * exact value (parsed as {@link java.math.BigDecimal} rather than through a {@code double}), so a
 * body reformatted by a client middleware still finds its own stored response instead of a
 * {@code 422}. Array order is significant and preserved; a body that is not JSON at all is hashed
 * verbatim, and the validator rejects it before any effect could run. An empty or whitespace-only
 * body is "no JSON body" — the same request as an absent body — because Jackson reports it as a
 * {@code MissingNode}, not as JSON that could be rendered.
 *
 * <p>Every field is written to the digest with a four-byte length prefix, so no combination of
 * method, path, version and body can be rearranged into a different request without changing the
 * digest.
 */
public final class RequestFingerprint {

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private RequestFingerprint() {
    }

    /** The lowercase hex SHA-256 of the framed fields; {@code null} version means "no header sent". */
    public static String of(String method, String path, String apiVersion, byte[] body) {
        MessageDigest digest = sha256();
        frame(digest, method);
        frame(digest, path);
        frame(digest, apiVersion == null ? "" : apiVersion);
        frame(digest, canonicalJson(body));
        return HexFormat.of().formatHex(digest.digest());
    }

    /** The canonical rendering of a JSON body; empty for an absent body, verbatim for non-JSON. */
    static String canonicalJson(byte[] body) {
        if (body == null || body.length == 0) {
            return "";
        }
        JsonNode tree;
        try {
            tree = JSON.readTree(body);
        } catch (RuntimeException notJson) {
            return new String(body, StandardCharsets.UTF_8);
        }
        if (tree == null || tree.isMissingNode()) {
            // Jackson answers a whitespace-only body with MissingNode: there is no JSON content to
            // canonicalise, so it is the same request as an absent body (FR-1.18)
            return "";
        }
        StringBuilder canonical = new StringBuilder(body.length);
        write(tree, canonical);
        return canonical.toString();
    }

    private static void write(JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            List<Map.Entry<String, JsonNode>> fields = new ArrayList<>(node.properties());
            fields.sort(Map.Entry.comparingByKey(Comparator.naturalOrder()));
            out.append('{');
            for (int i = 0; i < fields.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                writeString(fields.get(i).getKey(), out);
                out.append(':');
                write(fields.get(i).getValue(), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            int i = 0;
            for (JsonNode item : node) {
                if (i++ > 0) {
                    out.append(',');
                }
                write(item, out);
            }
            out.append(']');
        } else if (node.isString()) {
            writeString(node.stringValue(), out);
        } else if (node.isIntegralNumber()) {
            out.append(node.bigIntegerValue());
        } else if (node.isFloatingPointNumber()) {
            out.append(node.decimalValue().stripTrailingZeros().toPlainString());
        } else if (node.isBoolean()) {
            out.append(node.booleanValue());
        } else if (node.isNull()) {
            out.append("null");
        } else {
            throw new IllegalStateException("unexpected JSON node in a parsed body: " + node.getClass());
        }
    }

    private static void writeString(String value, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        out.append("\\u%04x".formatted((int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private static void frame(MessageDigest digest, String part) {
        byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JRE", e);
        }
    }
}
