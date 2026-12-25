package dev.ledgerline.api.auth;

import dev.ledgerline.api.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * Authentication and CSRF for the API.
 *
 * <p>Two credentials, two authorities: a bearer API key authenticates every {@code /v1} path
 * except the dashboard-only ones ({@code /v1/api_keys}, {@code /auth/me}, {@code /auth/logout}),
 * which require the {@code SESSION} authority a dashboard cookie carries. Everything else
 * (login, health, docs) is public, and every rejection is problem+json.
 *
 * <p>Filter order is load-bearing: {@code RequestIdFilter} first (so even a filter-written 401 or
 * 403 carries the request id its log lines use), then {@link ApiKeyAuthenticationFilter}, then
 * {@link ApiVersionHeaderFilter} (which applies the version header to session principals). The
 * session itself is loaded from the {@link SecurityContextRepository} by the chain's own
 * {@code SecurityContextHolderFilter}; login stores it there.
 *
 * <p>Only login creates a session. A bearer key is sent and checked on every request, so storing its
 * authentication would grow the session store with each call and hand out a cookie that keeps
 * working after the key is revoked.
 *
 * <p>CSRF applies to mutating session requests only: bearer requests are exempt because the
 * credential is not ambient, and {@code /auth/login} is exempt because no session (and therefore
 * no token) exists yet. The token travels as the {@code ll_csrf} cookie and is submitted in
 * {@code X-CSRF-Token}; failure is {@code 403 csrf_token_invalid}.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    /** Mutating methods under CSRF protection; the filter chain applies them to session requests. */
    private static final java.util.Set<String> MUTATING = java.util.Set.of("POST", "PUT", "PATCH", "DELETE");

    @Bean
    SecurityFilterChain ledgerlineSecurity(HttpSecurity http, RequestIdFilter requestIdFilter,
            ApiKeyService apiKeys, ApiKeyRateLimiter limiter, ObjectMapper json,
            SecurityContextRepository sessions) throws Exception {
        ProblemResponses problems = new ProblemResponses(json);
        ApiKeyAuthenticationFilter apiKeyFilter = new ApiKeyAuthenticationFilter(apiKeys, limiter, problems);
        ApiVersionHeaderFilter versionFilter = new ApiVersionHeaderFilter(problems);

        CookieCsrfTokenRepository csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookieName("ll_csrf");
        csrf.setHeaderName("X-CSRF-Token");
        csrf.setCookiePath("/");

        http
                .csrf(configurer -> configurer
                        .csrfTokenRepository(csrf)
                        // plain token, not the XOR/BREACH encoding: the SPA submits the raw cookie value
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .requireCsrfProtectionMatcher(SecurityConfig::requiresCsrf))
                // Login saves its own session. Setting a creation policy here, even the default one, adds
                // a filter that saves every authenticated request into a session, API keys included; with
                // this line, adding a policy later stops the application from starting.
                .sessionManagement(session -> session.requireExplicitAuthenticationStrategy(true))
                .securityContext(context -> context.securityContextRepository(sessions))
                // anonymous requests must not create a session just to remember where they were going
                .requestCache(AbstractHttpConfigurer::disable)
                .addFilterBefore(requestIdFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(apiKeyFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(versionFilter, ApiKeyAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/v1/api_keys/**", "/auth/me", "/auth/logout").hasAuthority(Authorities.SESSION)
                        .requestMatchers("/v1/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new ProblemAuthenticationEntryPoint(problems))
                        .accessDeniedHandler(new ProblemAccessDeniedHandler(problems)));
        return http.build();
    }

    /** Bearer requests and login are outside CSRF; everything else mutating needs the token. */
    private static boolean requiresCsrf(HttpServletRequest request) {
        return MUTATING.contains(request.getMethod())
                && !"/auth/login".equals(request.getRequestURI())
                && request.getHeader(HttpHeaders.AUTHORIZATION) == null;
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    FilterRegistrationBean<RequestIdFilter> requestIdFilterRegistration(RequestIdFilter filter) {
        FilterRegistrationBean<RequestIdFilter> registration = new FilterRegistrationBean<>(filter);
        // runs inside the security chain instead, so it is guaranteed to precede authentication
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Argon2id with Spring Security's documented defaults, backed by BouncyCastle. Used for
     * dashboard passwords; never for API keys, which are peppered HMACs.
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }
}
