package dev.ledgerline.api.webhooks;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * The endpoint URL contract (decision K23): HTTPS by default, {@code http://} only while
 * {@code ledgerline.webhooks.allow-insecure-urls} is on (compose's webhook-sink).
 */
class WebhookEndpointUrlTest {

    @Test
    void httpsUrlsAreAlwaysAccepted() {
        assertDoesNotThrow(() -> WebhookEndpointService.validateUrl("https://merchant.example.test/hooks", false));
        assertDoesNotThrow(() -> WebhookEndpointService.validateUrl("https://merchant.example.test/hooks", true));
    }

    @Test
    void httpUrlsAreRejectedUnlessInsecureUrlsAreAllowed() {
        assertThrows(IllegalArgumentException.class,
                () -> WebhookEndpointService.validateUrl("http://webhook-sink:8090/hooks", false));
        assertDoesNotThrow(() -> WebhookEndpointService.validateUrl("http://webhook-sink:8090/hooks", true));
    }

    @Test
    void otherSchemesAreRejectedEvenWhenInsecureUrlsAreAllowed() {
        assertThrows(IllegalArgumentException.class,
                () -> WebhookEndpointService.validateUrl("ftp://merchant.example.test/hooks", true));
        assertThrows(IllegalArgumentException.class,
                () -> WebhookEndpointService.validateUrl("mailto:merchant@example.test", true));
    }

    @Test
    void urlsWithoutAHostAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> WebhookEndpointService.validateUrl("https:///hooks", false));
        assertThrows(IllegalArgumentException.class,
                () -> WebhookEndpointService.validateUrl("http:///hooks", true));
        assertThrows(IllegalArgumentException.class, () -> WebhookEndpointService.validateUrl("not a url", true));
    }
}
