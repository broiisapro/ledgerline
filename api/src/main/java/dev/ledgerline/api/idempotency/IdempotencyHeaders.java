package dev.ledgerline.api.idempotency;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Which response headers are part of a stored idempotent response (FR-1.18). Everything else —
 * {@code Date}, connection headers, server banners — is either regenerated per response or
 * meaningless on a replay, so it is deliberately not persisted.
 */
final class IdempotencyHeaders {

    static final Set<String> ALLOWED = Set.of("Content-Type", "Location");

    private IdempotencyHeaders() {
    }

    /** The allowlisted subset of a captured header map, with canonical header names. */
    static Map<String, List<String>> allowed(Map<String, List<String>> headers) {
        Map<String, List<String>> allowed = new LinkedHashMap<>();
        headers.forEach((name, values) -> ALLOWED.stream()
                .filter(canonical -> canonical.equalsIgnoreCase(name))
                .findFirst()
                .ifPresent(canonical -> allowed.put(canonical, List.copyOf(values))));
        return allowed;
    }

    static boolean isAllowed(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return ALLOWED.stream().anyMatch(allowed -> allowed.toLowerCase(Locale.ROOT).equals(lower));
    }
}
