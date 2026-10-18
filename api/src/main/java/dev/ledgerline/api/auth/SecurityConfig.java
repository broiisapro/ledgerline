package dev.ledgerline.api.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Temporary wiring that keeps every request open while Spring Security is on the classpath.
 *
 * <p>Added by issue #17 so the Wave 1 dependency set can land (and be locked) before authentication
 * exists; issue #19 replaces this class with the real configuration: {@code /v1/**} requires an API
 * key or a session, {@code /auth/login}, {@code /actuator/health}, {@code /docs} and
 * {@code /openapi.yaml} stay public, and session cookies get CSRF protection. Permitting
 * everything here is deliberate and must not survive #19.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain permitEverything(HttpSecurity http) throws Exception {
        http
                // no session or key exists yet, so nothing could carry a CSRF token
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll());
        return http.build();
    }
}
