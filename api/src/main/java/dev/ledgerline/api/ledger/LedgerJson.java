package dev.ledgerline.api.ledger;

import java.util.Map;
import java.util.TreeMap;
import org.jooq.JSONB;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code jsonb} metadata codec: journal entries and accounts carry a flat
 * {@code Map<String, String>}, which is stored as a JSON object. Keys are serialised in sorted
 * order so the same map always produces the same bytes.
 */
final class LedgerJson {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };

    private LedgerJson() {
    }

    static JSONB toJsonb(Map<String, String> metadata) {
        return JSONB.valueOf(toJson(metadata));
    }

    static String toJson(Map<String, String> metadata) {
        if (metadata.isEmpty()) {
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
        return fromJson(jsonb.data());
    }

    static Map<String, String> fromJson(String json) {
        try {
            return Map.copyOf(MAPPER.readValue(json, STRING_MAP));
        } catch (JacksonException failure) {
            throw new IllegalStateException("stored metadata is not a JSON object of strings: " + json, failure);
        }
    }
}
