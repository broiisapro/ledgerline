package dev.ledgerline.sim.http;

import dev.ledgerline.sim.SimClock;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The simulator app's single system-clock touch point, mirroring the api module's {@code TimeConfig}
 * (decision A4). The class carries that exact simple name on purpose: the ArchUnit rule that bans
 * {@code Clock.systemUTC()} outside a class named {@code TimeConfig} exempts it by name, and every
 * other class in {@code dev.ledgerline} takes the {@link Clock} it needs as a dependency.
 *
 * <p>The bean is a {@link SimClock} over the system clock, so {@code POST /sim/v1/clock/advance} can
 * move the simulator forward without restarting it.
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfig {

    @Bean
    public SimClock simClock() {
        return new SimClock(Clock.systemUTC());
    }
}
