package dev.ledgerline.api.common;

import dev.ledgerline.api.sim.SimControlProperties;
import dev.ledgerline.sim.SimClock;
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
 *
 * <p>In demo mode the clock is a {@link SimClock} wrapping the system clock, so
 * {@code POST /sim-control/clock/advance} moves business time for the ledger and for the
 * processor together — in embedded mode the engine holds this same bean — while the process keeps
 * running in real time; workers and schedulers read this clock and therefore observe the advance.
 * A restart must not move that time backwards, so {@code DemoClockRestorer} applies the last
 * advanced instant persisted in {@code demo_clock} before the scheduled workers start (decision
 * K45). Outside demo mode the bean is plain {@code Clock.systemUTC()} and no demo table is read.
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfig {

    @Bean
    public Clock clock(SimControlProperties sim) {
        Clock system = Clock.systemUTC();
        return sim.enabled() ? new SimClock(system) : system;
    }
}
