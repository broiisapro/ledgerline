package dev.ledgerline.api.payments;

import java.util.Map;
import java.util.TreeMap;
import org.jooq.JSONB;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code jsonb} metadata codec for the payments rows: intents and refunds carry a flat
 * {@code Map<String, String>} stored as a JSON object. Keys are serialised in sorted order so the
 * same map always produces the same bytes, which the idempotency fingerprint likes.
 */
final class PaymentJson {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };

    private PaymentJson() {
    }

    static JSONB toJsonb(Map<String, String> metadata) {
        return JSONB.valueOf(toJson(metadata));
    }

    static String toJson(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return "{}";
        }
        try {
            return MAPPER.writeValueAsString(new TreeMap<>(metadata));
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("metadata is not serialisable as a JSON object", failure);
        }
    }

    static Map<String, String> fromJsonb(JSONB jsonb) {
        if (jsonb == null || jsonb.data() == null || jsonb.data().isBlank()) {
            return Map.of();
        }
        try {
            return Map.copyOf(MAPPER.readValue(jsonb.data(), STRING_MAP));
        } catch (JacksonException failure) {
            throw new IllegalStateException("stored metadata is not a JSON object of strings: " + jsonb.data(),
                    failure);
        }
    }
}
