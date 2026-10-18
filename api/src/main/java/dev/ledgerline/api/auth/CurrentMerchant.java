package dev.ledgerline.api.auth;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import java.util.Optional;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;

/**
 * The merchant a request is acting as, and the API version it is rendered at (decisions K10, K11).
 *
 * <p>Request-scoped: one instance per HTTP request, reading the {@link MerchantPrincipal} the
 * authentication filter put into the security context. On a {@code /v1} path the principal is
 * always present (the security chain requires authentication first); {@link #require()} throws
 * {@link AuthenticationCredentialsNotFoundException}, answered as {@code 401}, if code on a public
 * path ever calls it without a merchant.
 */
@Component
@RequestScope
public class CurrentMerchant {

    private MerchantPrincipal principal;

    /** The authenticated merchant; never null on an authenticated request. */
    public MerchantId require() {
        return principal().merchantId();
    }

    /**
     * The version this request's responses are rendered at: the {@code Ledgerline-Version} header
     * if present, else the API key's pin, else {@link ApiVersion#DEFAULT} (decision K9). An unknown
     * header value was already rejected with {@code 400 unknown_api_version} by the filter.
     */
    public ApiVersion apiVersion() {
        return principal().apiVersion();
    }

    /**
     * The signed-in dashboard user, present only when the request authenticated with a session
     * (API keys belong to a merchant, not a person).
     */
    public Optional<String> userId() {
        return Optional.ofNullable(principal().userId());
    }

    private MerchantPrincipal principal() {
        if (principal == null) {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof MerchantPrincipal resolved) {
                principal = resolved;
            } else {
                throw new AuthenticationCredentialsNotFoundException("no merchant is authenticated for this request");
            }
        }
        return principal;
    }
}
