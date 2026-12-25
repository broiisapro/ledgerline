package dev.ledgerline.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class RateLimitPropertiesTest {

    /** The API contract promises these numbers. */
    @Test
    void aKeyWithoutItsOwnLimitGets100RequestsASecondAndBurstsOf200() throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("shipped", new ClassPathResource("application-ratelimit.yaml"))
                .forEach(environment.getPropertySources()::addLast);

        RateLimitProperties shipped = Binder.get(environment)
                .bind("ledgerline.ratelimit", RateLimitProperties.class)
                .get();

        assertEquals(new RateLimit(100, 200), shipped.limit());
    }
}
