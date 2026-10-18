package dev.ledgerline.api.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;

/**
 * The contract's {@code ApiKey}: {@code secret} is present only on the response that minted it
 * (create or roll), and every other field comes from the stored row. Null fields are omitted, so a
 * list response never carries a {@code secret} key at all.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiKeyResponse(String id, String name, String displayPrefix, String status, String defaultApiVersion,
        String secret, OffsetDateTime lastUsedAt, OffsetDateTime createdAt, OffsetDateTime rolledAt,
        OffsetDateTime revokedAt) {

    static ApiKeyResponse from(IssuedApiKey issued) {
        return new ApiKeyResponse(issued.id(), issued.name(), issued.displayPrefix(), ApiKeyView.ACTIVE,
                issued.apiVersion().value(), issued.secret(), null, issued.createdAt(), null, null);
    }

    static ApiKeyResponse from(ApiKeyView view) {
        return new ApiKeyResponse(view.id(), view.name(), view.displayPrefix(), view.status(),
                view.apiVersion().value(), view.secret(), view.lastUsedAt(), view.createdAt(), view.rolledAt(),
                view.revokedAt());
    }
}
