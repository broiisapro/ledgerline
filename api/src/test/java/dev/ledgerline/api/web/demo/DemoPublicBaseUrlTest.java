package dev.ledgerline.api.web.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.env.MockEnvironment;

/**
 * The public origin of the demo service (issue #158): the hosted value wins and is normalised, and
 * an unset value falls back to the server the API is running instead of a hard-coded address.
 */
class DemoPublicBaseUrlTest {

    @Test
    void theConfiguredOriginWinsAndTrailingSlashesAreRemoved() {
        DemoPublicBaseUrl baseUrl = new DemoPublicBaseUrl("  https://ledgerline-demo.onrender.com/  ",
                new StaticApplicationContext());

        assertEquals("https://ledgerline-demo.onrender.com", baseUrl.origin());
        assertEquals("https://ledgerline-demo.onrender.com/demo/webhook-sink", baseUrl.sinkUrl());
    }

    @Test
    void anUnsetOriginFallsBackToTheServerPort() {
        GenericApplicationContext context = new GenericApplicationContext();
        context.setEnvironment(new MockEnvironment().withProperty("server.port", "9099"));

        DemoPublicBaseUrl baseUrl = new DemoPublicBaseUrl("", context);

        assertEquals("http://localhost:9099", baseUrl.origin());
        assertEquals("http://localhost:9099/demo/webhook-sink", baseUrl.sinkUrl());
    }
}
