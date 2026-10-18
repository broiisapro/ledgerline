package dev.ledgerline.api.auth;

import dev.ledgerline.api.web.RequestIdFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Authentication for the API (decisions K11, K14): {@code /v1/**} requires a merchant, everything
 * else (login, health, docs) is public, and every rejection is problem+json.
 *
 * <p>The chain order is {@code RequestIdFilter} first — every response, including a 401 written by
 * a filter, must carry the request id its log lines use — then {@link ApiKeyAuthenticationFilter}.
 * Issue #20 adds the session cookie filter and CSRF protection for session-authenticated mutating
 * requests; bearer-key requests stay outside CSRF.
 *
 * <p>{@code RequestIdFilter} is added to the security chain and its servlet-container registration
 * is disabled, so it runs exactly once and runs before authentication; its behaviour is unchanged.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain ledgerlineSecurity(HttpSecurity http, RequestIdFilter requestIdFilter,
            ApiKeyService apiKeys, ObjectMapper json) throws Exception {
        ProblemResponses problems = new ProblemResponses(json);
        ApiKeyAuthenticationFilter apiKeyFilter = new ApiKeyAuthenticationFilter(apiKeys, problems);

        http
                // no session exists yet; issue #20 enables sessions and CSRF for them
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(requestIdFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(apiKeyFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/v1/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(errors ->
                        errors.authenticationEntryPoint(new ProblemAuthenticationEntryPoint(problems)));
        return http.build();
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
     * dashboard passwords (issue #20); never for API keys, which are peppered HMACs.
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }
}
