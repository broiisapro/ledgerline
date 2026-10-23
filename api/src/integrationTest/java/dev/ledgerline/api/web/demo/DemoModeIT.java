package dev.ledgerline.api.web.demo;

import dev.ledgerline.api.PostgresIT;
import org.springframework.test.context.TestPropertySource;

/**
 * Shared setup for the demo-hygiene integration tests: demo mode on, and HTTP webhook URLs allowed
 * because a demo epoch registers its embedded sink at a local origin (issue #158). It uses the same
 * {@code @TestPropertySource} as {@code DemoModeSessionIT} so both share one cached Spring context
 * instead of adding another pool to the shared Testcontainers database (decision K28).
 *
 * <p>The demo login password is the documented default the code uses when
 * {@code LEDGERLINE_DEMO_PASSWORD} is unset; tests do not override it, which is what keeps the
 * context key identical.
 */
@TestPropertySource(properties = {
        "ledgerline.sim.enabled=true",
        "ledgerline.webhooks.allow-insecure-urls=true"
})
abstract class DemoModeIT extends PostgresIT {

    static final String DEMO_EMAIL = "demo@ledgerline.test";
    static final String DEMO_PASSWORD = "demo-password";
}
