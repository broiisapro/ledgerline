package dev.ledgerline.api.auth;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import java.util.Objects;

/**
 * The merchant a request is acting as, resolved from a bearer API key (issue #19) or a dashboard
 * session (issue #20), together with the API version the request is rendered at.
 *
 * <p>The version is already resolved when this record is built: {@code Ledgerline-Version} header
 * first, then the key's pinned version, then {@link ApiVersion#DEFAULT} (decision K9).
 *
 * <p>{@code userId} is set for session principals and null for API keys, which belong to a merchant
 * rather than to a person; {@link CurrentMerchant#userId()} exposes it.
 */
public record MerchantPrincipal(MerchantId merchantId, ApiVersion apiVersion, String userId) {

    public MerchantPrincipal {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(apiVersion, "apiVersion");
    }

    /** A principal resolved from an API key: no user is involved. */
    public MerchantPrincipal(MerchantId merchantId, ApiVersion apiVersion) {
        this(merchantId, apiVersion, null);
    }
}
