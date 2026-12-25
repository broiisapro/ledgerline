package dev.ledgerline.api.auth;

import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.web.ApiProblem;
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
 * Authenticates {@code Authorization: Bearer sk_test_…} requests.
 *
 * <p>It runs after {@code RequestIdFilter} and before authorization. A missing, malformed, unknown
 * or revoked key leaves the request anonymous, and the chain's entry point answers the uniform
 * {@code 401 unauthenticated}. A valid key resolves the API version — {@code Ledgerline-Version}
 * header first, then the key's pin, then {@link ApiVersion#DEFAULT} — and an unknown header value
 * is rejected here with {@code 400 unknown_api_version}, because the version applies to every
 * response and the controllers should never have to think about it.
 *
 * <p>The key's request limit is checked as soon as the key is known, so every answer to a valid key
 * carries the {@code RateLimit-*} headers, whatever its status, and a request over the limit costs
 * nothing beyond the key lookup.
 *
 * <p>Constructed by {@link SecurityConfig} rather than declared as a bean: a {@code Filter} bean
 * would also be registered with the servlet container, outside the security chain, and run twice.
 */
class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    static final String VERSION_HEADER = "Ledgerline-Version";

    private static final String BEARER = "Bearer ";

    private final ApiKeyService apiKeys;
    private final ApiKeyRateLimiter limiter;
    private final ProblemResponses problems;

    ApiKeyAuthenticationFilter(ApiKeyService apiKeys, ApiKeyRateLimiter limiter, ProblemResponses problems) {
        this.apiKeys = apiKeys;
        this.limiter = limiter;
        this.problems = problems;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.startsWith(BEARER)) {
            chain.doFilter(request, response);
            return;
        }

        Optional<ApiKeyService.AuthenticatedKey> authenticated = apiKeys.authenticateKey(header.substring(BEARER.length()).trim());
        if (authenticated.isEmpty()) {
            // anonymous; authorization rejects /v1 paths and the entry point shapes the 401
            chain.doFilter(request, response);
            return;
        }

        ApiKeyService.AuthenticatedKey key = authenticated.get();
        ApiKeyRateLimiter.Decision decision = limiter.check(key.keyId(), key.requestsPerSecond());
        response.setHeader("RateLimit-Limit", Integer.toString(decision.limit().burst()));
        response.setHeader("RateLimit-Remaining", Long.toString(decision.remaining()));
        response.setHeader("RateLimit-Reset", Long.toString(decision.resetSeconds()));
        if (!decision.allowed()) {
            problems.rateLimited(response, decision, requestId(request));
            return;
        }

        ApiVersion version = key.principal().apiVersion();
        String requested = request.getHeader(VERSION_HEADER);
        if (requested != null && !requested.isBlank()) {
            Optional<ApiVersion> parsed = ApiVersion.parse(requested);
            if (parsed.isEmpty()) {
                problems.unknownApiVersion(response, requested, requestId(request));
                return;
            }
            version = parsed.get();
        }

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new MerchantPrincipal(key.principal().merchantId(), version), null,
                List.of(new SimpleGrantedAuthority(Authorities.API_KEY))));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
