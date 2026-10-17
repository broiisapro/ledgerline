package dev.ledgerline.api.common;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The single place in the application that touches the system clock.
 *
 * <p>Every other class takes the {@link Clock} it needs as a dependency, which is what makes
 * point-in-time balances, the simulated clock in demo mode and every time-dependent test possible
 * (FR-1.4, FR-1.7, PRD section 5). An ArchUnit rule fails the build if any other class calls
 * {@code Instant.now()}, {@code LocalDate.now()} or {@code Clock.systemUTC()} directly.
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
