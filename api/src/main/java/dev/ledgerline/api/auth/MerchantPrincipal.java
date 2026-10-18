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
 */
public record MerchantPrincipal(MerchantId merchantId, ApiVersion apiVersion) {

    public MerchantPrincipal {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(apiVersion, "apiVersion");
    }
}
