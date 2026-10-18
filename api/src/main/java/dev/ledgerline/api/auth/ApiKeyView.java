package dev.ledgerline.api.auth;

import dev.ledgerline.api.versioning.ApiVersion;
import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * An API key as the dashboard sees it ({@code GET /v1/api_keys} and friends). {@code secret} is
 * set only on the response of the call that minted it (create or roll), because the plaintext is
 * never stored; everything else is read from the row.
 */
public record ApiKeyView(String id, String name, String displayPrefix, String status, ApiVersion apiVersion,
        String secret, OffsetDateTime lastUsedAt, OffsetDateTime createdAt, OffsetDateTime rolledAt,
        OffsetDateTime revokedAt) {

    public static final String ACTIVE = "active";
    public static final String REVOKED = "revoked";

    public ApiKeyView {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(displayPrefix, "displayPrefix");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(apiVersion, "apiVersion");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
