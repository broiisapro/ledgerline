package dev.ledgerline.api.web.sim;

import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.Authorities;
import dev.ledgerline.api.auth.MerchantPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates a bearer API key inside the demo-only {@code /sim-control/**} chain, so the clock
 * read can be used by both the dashboard session and the smoke check without opening the rest of
 * the console to keys (decision K45).
 *
 * <p>The chain is a separate, higher-priority security chain and the shared
 * {@code ApiKeyAuthenticationFilter} belongs to the main chain's package, so this small filter
 * resolves the presented secret through the same {@link ApiKeyService} and grants the same
 * {@code API_KEY} authority. Only {@code GET /sim-control/clock} accepts that authority; every
 * other path in the chain still requires {@code SESSION}. A request that already carries a
 * session keeps it. An unknown or malformed key stays anonymous and the chain's entry point
 * answers the uniform {@code 401 unauthenticated}.
 */
final class SimControlBearerAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    private final ApiKeyService apiKeys;

    SimControlBearerAuthenticationFilter(ApiKeyService apiKeys) {
        this.apiKeys = apiKeys;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            chain.doFilter(request, response);
            return;
        }
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.startsWith(BEARER)) {
            chain.doFilter(request, response);
            return;
        }

        Optional<MerchantPrincipal> principal = apiKeys.authenticate(header.substring(BEARER.length()).trim());
        if (principal.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                principal.get(), null, List.of(new SimpleGrantedAuthority(Authorities.API_KEY))));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
