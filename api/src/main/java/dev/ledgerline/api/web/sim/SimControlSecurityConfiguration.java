package dev.ledgerline.api.web.sim;

import dev.ledgerline.api.auth.Authorities;
import dev.ledgerline.api.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * The security chain behind {@code /sim-control/*} (FR-1.29, decision K14): demo mode only, and
 * then <em>sessions only</em> — a dashboard cookie with the {@code SESSION} authority, never a
 * bearer key — with the same {@code ll_csrf} cookie / {@code X-CSRF-Token} contract as the rest of
 * the dashboard's mutating paths.
 *
 * <p>It is a separate chain, matched before the main one, because the main chain is the API's and
 * this surface has a different rule; it still loads the session through the shared
 * {@link SecurityContextRepository} and runs {@link RequestIdFilter} first, so an error here
 * carries the request's own id. When demo mode is off there is no chain and no controller, and the
 * paths answer {@code 404}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
public class SimControlSecurityConfiguration {

    @Bean
    @Order(1)
    SecurityFilterChain simControlSecurity(HttpSecurity http, RequestIdFilter requestIdFilter, ObjectMapper json,
            SecurityContextRepository sessions) throws Exception {
        SimControlProblems problems = new SimControlProblems(json);

        CookieCsrfTokenRepository csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookieName("ll_csrf");
        csrf.setHeaderName("X-CSRF-Token");
        csrf.setCookiePath("/");

        http
                .securityMatcher("/sim-control/**")
                .csrf(configurer -> configurer
                        .csrfTokenRepository(csrf)
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        // bearer requests are CSRF-exempt like everywhere else, so they read as a
                        // missing session (401) instead of a CSRF failure; they still cannot use
                        // these controls
                        .requireCsrfProtectionMatcher(SimControlSecurityConfiguration::requiresCsrf))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .securityContext(context -> context.securityContextRepository(sessions))
                .requestCache(AbstractHttpConfigurer::disable)
                .addFilterBefore(requestIdFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests.anyRequest().hasAuthority(Authorities.SESSION))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems));
        return http.build();
    }

    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");

    private static boolean requiresCsrf(HttpServletRequest request) {
        return MUTATING.contains(request.getMethod())
                && request.getHeader(HttpHeaders.AUTHORIZATION) == null;
    }
}
