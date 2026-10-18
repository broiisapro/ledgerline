package dev.ledgerline.api.auth;

import dev.ledgerline.api.versioning.ApiVersion;
import java.util.Objects;

/**
 * The result of minting an API key: the full secret is returned here and never again, because only
 * its HMAC is stored ({@link ApiKeyService}).
 */
public record IssuedApiKey(String id, String secret, String displayPrefix, ApiVersion apiVersion) {

    public IssuedApiKey {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(displayPrefix, "displayPrefix");
        Objects.requireNonNull(apiVersion, "apiVersion");
    }
}
