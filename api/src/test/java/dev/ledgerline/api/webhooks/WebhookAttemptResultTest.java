package dev.ledgerline.api.webhooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The FR-1.20 classification of an attempt: only 2xx succeeded; anything else retries. */
class WebhookAttemptResultTest {

    @Test
    void aTwoHundredToTwoNinetyNineIsASuccess() {
        WebhookDispatcher.AttemptResult result = WebhookDispatcher.AttemptResult.responded(204, 12, "ok");

        assertTrue(result.succeeded());
        assertEquals("success", result.outcome());
        assertEquals(204, result.statusCode());
        assertEquals("ok", result.responseExcerpt());
    }

    @Test
    void aFiveHundredIsAServerErrorAndAThreeOrFourHundredIsAClientError() {
        assertEquals("server_error", WebhookDispatcher.AttemptResult.responded(500, 3, "boom").outcome());
        assertEquals("client_error", WebhookDispatcher.AttemptResult.responded(404, 3, "gone").outcome());
        assertEquals("client_error", WebhookDispatcher.AttemptResult.responded(302, 3, "").outcome(),
                "redirects are never followed");
    }

    @Test
    void transportFailuresKeepTheirClass() {
        WebhookDispatcher.AttemptResult timeout = WebhookDispatcher.AttemptResult.transportFailure("timeout", 10_000);

        assertFalse(timeout.succeeded());
        assertEquals("timeout", timeout.outcome());
        assertEquals(0, timeout.statusCode());
        assertEquals("connection_error",
                WebhookDispatcher.AttemptResult.transportFailure("connection_error", 4).outcome());
    }
}
