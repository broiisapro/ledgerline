package dev.ledgerline.api.versioning;

import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * A published API version, named by its date ({@code Ledgerline-Version}, FR-1.21).
 *
 * <p>Phase 1 ships two: {@link #V_2026_11_01} renders timestamps as Unix seconds and
 * {@link #V_2027_02_01} renders them as RFC 3339 strings and reports refunds as
 * {@code {total_minor, count}}. An unknown value is a client error, never a fallback.
 */
public record ApiVersion(String value) implements Comparable<ApiVersion> {

    public static final ApiVersion V_2026_11_01 = new ApiVersion("2026-11-01");
    public static final ApiVersion V_2027_02_01 = new ApiVersion("2027-02-01");

    /** The version a request gets when neither the key nor the request names one. */
    public static final ApiVersion DEFAULT = V_2026_11_01;

    /** The newest published version; every canonical representation is rendered from this one. */
    public static final ApiVersion LATEST = V_2027_02_01;

    public ApiVersion {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("an API version is a date such as 2027-02-01");
        }
    }

    /** All published versions, oldest first. */
    public static Stream<ApiVersion> published() {
        return Stream.of(V_2026_11_01, V_2027_02_01);
    }

    /** The version named by a header or stored on an API key, or empty when it is not published. */
    public static Optional<ApiVersion> parse(String value) {
        return published().filter(version -> version.value.equals(value)).findFirst();
    }

    /** Like {@link #parse(String)} but throws the exception the error handler maps to a 400. */
    public static ApiVersion require(String value) {
        return parse(value).orElseThrow(() -> new UnknownApiVersionException(value));
    }

    public boolean isLatest() {
        return equals(LATEST);
    }

    @Override
    public int compareTo(ApiVersion other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value;
    }
}
