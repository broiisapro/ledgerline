package dev.ledgerline.api.auth;

import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies the {@code Ledgerline-Version} header to a principal that came from the dashboard
 * session.
 *
 * <p>Bearer requests get their version in {@link ApiKeyAuthenticationFilter}, which already knows
 * the key's pin. Session principals are loaded from the session before this filter runs, so this is
 * where a header on a dashboard request overrides the session's {@link ApiVersion#DEFAULT}; an
 * unknown value is rejected with {@code 400 unknown_api_version}, exactly like a bearer request.
 */
class ApiVersionHeaderFilter extends OncePerRequestFilter {

    private final ProblemResponses problems;

    ApiVersionHeaderFilter(ProblemResponses problems) {
        this.problems = problems;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof MerchantPrincipal principal) {
            String requested = request.getHeader(ApiKeyAuthenticationFilter.VERSION_HEADER);
            if (requested != null && !requested.isBlank()) {
                Optional<ApiVersion> parsed = ApiVersion.parse(requested);
                if (parsed.isEmpty()) {
                    problems.unknownApiVersion(response, requested, requestId(request));
                    return;
                }
                if (!parsed.get().equals(principal.apiVersion())) {
                    MerchantPrincipal updated =
                            new MerchantPrincipal(principal.merchantId(), parsed.get(), principal.userId());
                    SecurityContext context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(updated,
                            authentication.getCredentials(), authentication.getAuthorities()));
                    SecurityContextHolder.setContext(context);
                }
            }
        }
        chain.doFilter(request, response);
    }

    private static String requestId(HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return requestId == null ? "req_unavailable" : requestId.toString();
    }
}
