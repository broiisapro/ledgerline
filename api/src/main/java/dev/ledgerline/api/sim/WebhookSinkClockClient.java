package dev.ledgerline.api.sim;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Moves the compose webhook sink's verification clock with the demo clock (decision K45).
 *
 * <p>The demo runs on a simulated clock ahead of wall time, so the Standard Webhooks five-minute
 * timestamp tolerance rejects its deliveries unless the reference consumer is told the same time.
 * The seed and the smoke already do that for their own advances; this client keeps the sink in step
 * with every advance made through {@code /sim-control/clock/advance}, so a demo visitor does not
 * create a delivery the sink considers "too new".
 *
 * <p>The sink is local test tooling, and it is not part of the demo's correctness: a sink that is
 * down, slow or misconfigured never fails the advance. The first failure is logged once at WARN;
 * later ones stay at DEBUG until a call succeeds again.
 */
final class WebhookSinkClockClient {

    private static final Logger LOG = LoggerFactory.getLogger(WebhookSinkClockClient.class);

    /** The sink's control path, see {@code tools/webhook-sink/src/server.ts}. */
    private static final String CLOCK_PATH = "/config/clock";

    private final URI endpoint;
    private final Duration timeout;
    private final HttpClient http;
    private final AtomicBoolean warned = new AtomicBoolean();

    /** A client that does nothing, for demo mode without a sink (embedded or a bare local run). */
    static WebhookSinkClockClient disabled() {
        return new WebhookSinkClockClient(null, Duration.ofSeconds(1));
    }

    /**
     * A client for {@code ledgerline.sim.webhook-sink-url}; a blank value disables it. An
     * unparseable value is disabled with one warning rather than failing the application, because
     * the sink is optional demo tooling.
     */
    static WebhookSinkClockClient at(String url, Duration timeout) {
        if (url == null || url.isBlank()) {
            return new WebhookSinkClockClient(null, timeout);
        }
        try {
            URI base = URI.create(url.strip().replaceAll("/+$", ""));
            if (base.getScheme() == null || base.getHost() == null) {
                throw new IllegalArgumentException("not an absolute URL");
            }
            return new WebhookSinkClockClient(base.resolve(CLOCK_PATH), timeout);
        } catch (IllegalArgumentException malformed) {
            LOG.warn("ledgerline.sim.webhook-sink-url is not a usable URL; the sink's clock stays "
                    + "where it is: {}", url);
            return new WebhookSinkClockClient(null, timeout);
        }
    }

    private WebhookSinkClockClient(URI endpoint, Duration timeout) {
        this.endpoint = endpoint;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** Tells the sink that the demo's current instant is {@code now}; never throws. */
    void moveTo(Instant now) {
        if (endpoint == null) {
            return;
        }
        String body = "{\"now\":\"" + DateTimeFormatter.ISO_INSTANT.format(now) + "\"}";
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() == 200) {
                warned.set(false);
                return;
            }
            warnOnce("the webhook sink answered " + response.statusCode() + " for PUT " + endpoint);
        } catch (HttpTimeoutException timeoutFailure) {
            warnOnce("the webhook sink did not answer PUT " + endpoint + " within " + timeout);
        } catch (ConnectException | UnresolvedAddressException unreachable) {
            warnOnce("cannot reach the webhook sink at " + endpoint + "; its clock stays where it is");
        } catch (IOException failure) {
            warnOnce("the call to the webhook sink failed at " + endpoint + "; its clock stays "
                    + "where it is: " + failure.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            warnOnce("the call to the webhook sink was interrupted at " + endpoint);
        }
    }

    private void warnOnce(String message) {
        if (warned.compareAndSet(false, true)) {
            LOG.warn(message);
        } else {
            LOG.debug(message);
        }
    }
}
