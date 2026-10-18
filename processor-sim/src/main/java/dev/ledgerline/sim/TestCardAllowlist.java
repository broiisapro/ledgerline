package dev.ledgerline.sim;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.yaml.snakeyaml.Yaml;

/**
 * The FR-1.11 test-card allowlist, loaded from {@code test-cards.yaml}. Ledgerline is a simulation:
 * only the tokens and PANs in that file are accepted, and anything else is a {@code test_mode_only}
 * rejection.
 *
 * <p>A payment method is either a {@code pm_test_...} token or an allowlisted PAN, optionally with
 * grouping spaces or dashes and an optional {@code |MM|YYYY|CVC} (or {@code |MM|YY|CVC}) suffix. The
 * match reduces the input immediately to brand, last four digits and expiry; the PAN and the CVC
 * never leave this method, and only the {@link Card} record is ever stored or logged.
 */
public final class TestCardAllowlist {

    public enum Behaviour {
        SUCCESS,
        DECLINE_GENERIC,
        DECLINE_INSUFFICIENT_FUNDS,
        DISPUTE_AFTER_SUCCESS,
        TIMEOUT
    }

    /** The reduced form of an accepted test card: never the full number, never the CVC. */
    public record Card(String brand, String last4, Integer expMonth, Integer expYear,
                       Behaviour behaviour, String declineCode) {

        public Card {
            Objects.requireNonNull(brand, "brand");
            Objects.requireNonNull(last4, "last4");
            Objects.requireNonNull(behaviour, "behaviour");
            if (last4.length() != 4) {
                throw new IllegalArgumentException("last4 must have four digits: " + last4);
            }
            if (expMonth != null && (expMonth < 1 || expMonth > 12)) {
                throw new IllegalArgumentException("expMonth must be 1..12: " + expMonth);
            }
        }
    }

    private final Map<String, Card> byToken;
    private final Map<String, Card> byPan;

    private TestCardAllowlist(Map<String, Card> byToken, Map<String, Card> byPan) {
        this.byToken = Map.copyOf(byToken);
        this.byPan = Map.copyOf(byPan);
    }

    /** The allowlist the simulator ships. */
    public static TestCardAllowlist fromClasspath() {
        return fromResource("/test-cards.yaml");
    }

    public static TestCardAllowlist fromResource(String resource) {
        try (InputStream in = TestCardAllowlist.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("test-card allowlist not found on the classpath: " + resource);
            }
            return parse(new Yaml().load(in));
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot read the test-card allowlist " + resource, failure);
        }
    }

    private static TestCardAllowlist parse(Map<String, Object> document) {
        if (document == null || !Objects.equals(document.get("version"), 1)) {
            throw new IllegalStateException("test-cards.yaml must declare version 1");
        }
        Map<String, Card> tokens = new LinkedHashMap<>();
        for (Map<String, Object> entry : entries(document, "tokens")) {
            tokens.put(requiredText(entry, "token"), card(entry, requiredText(entry, "last4")));
        }
        Map<String, Card> pans = new LinkedHashMap<>();
        for (Map<String, Object> entry : entries(document, "cards")) {
            String pan = requiredText(entry, "pan");
            if (!pan.matches("\\d{16}")) {
                throw new IllegalStateException("a test PAN must be sixteen digits");
            }
            pans.put(pan, card(entry, pan.substring(pan.length() - 4)));
        }
        if (tokens.isEmpty() || pans.isEmpty()) {
            throw new IllegalStateException("test-cards.yaml must declare both tokens and cards");
        }
        return new TestCardAllowlist(tokens, pans);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> document, String key) {
        Object value = document.get(key);
        if (value == null) {
            return List.of();
        }
        return (List<Map<String, Object>>) value;
    }

    private static String requiredText(Map<String, Object> entry, String key) {
        Object value = entry.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalStateException("test-card entry is missing " + key);
        }
        return String.valueOf(value);
    }

    private static Card card(Map<String, Object> entry, String last4) {
        String declineCode = entry.get("decline_code") == null ? null : String.valueOf(entry.get("decline_code"));
        return new Card(requiredText(entry, "brand").toLowerCase(Locale.ROOT), last4, null, null,
                behaviour(entry), declineCode);
    }

    private static Behaviour behaviour(Map<String, Object> entry) {
        String value = requiredText(entry, "behaviour");
        return switch (value) {
            case "success" -> Behaviour.SUCCESS;
            case "decline_generic" -> Behaviour.DECLINE_GENERIC;
            case "decline_insufficient_funds" -> Behaviour.DECLINE_INSUFFICIENT_FUNDS;
            case "dispute_after_success" -> Behaviour.DISPUTE_AFTER_SUCCESS;
            case "timeout" -> Behaviour.TIMEOUT;
            default -> throw new IllegalStateException("unknown test-card behaviour: " + value);
        };
    }

    /**
     * The allowlist's answer for a payment method: a reduced {@link Card}, or empty when the method
     * is not a documented token and not an allowlisted PAN. This is the only place a raw payment
     * method is read.
     */
    public Optional<Card> find(String paymentMethod) {
        if (paymentMethod == null) {
            return Optional.empty();
        }
        String trimmed = paymentMethod.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        if (trimmed.startsWith("pm_test_")) {
            return Optional.ofNullable(byToken.get(trimmed));
        }
        return parsePan(trimmed);
    }

    private Optional<Card> parsePan(String value) {
        String[] parts = value.split("\\|", -1);
        String pan = parts[0].replace(" ", "").replace("-", "");
        Card base = pan.matches("\\d{16}") ? byPan.get(pan) : null;
        if (base == null) {
            return Optional.empty();
        }
        if (parts.length == 1) {
            return Optional.of(base);
        }
        if (parts.length < 3 || parts.length > 4) {
            return Optional.empty();
        }
        if (!parts[1].matches("\\d{1,2}") || !parts[2].matches("\\d{2}|\\d{4}")) {
            return Optional.empty();
        }
        int expMonth = Integer.parseInt(parts[1]);
        int parsedYear = Integer.parseInt(parts[2]);
        int expYear = parts[2].length() == 2 ? 2000 + parsedYear : parsedYear;
        if (expMonth < 1 || expMonth > 12 || expYear < 2000 || expYear > 2100) {
            return Optional.empty();
        }
        if (parts.length == 4 && !parts[3].matches("\\d{3,4}")) {
            return Optional.empty();
        }
        return Optional.of(new Card(base.brand(), base.last4(), expMonth, expYear,
                base.behaviour(), base.declineCode()));
    }
}
