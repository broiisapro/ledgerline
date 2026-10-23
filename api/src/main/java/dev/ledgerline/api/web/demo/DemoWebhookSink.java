package dev.ledgerline.api.web.demo;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * The hosted demo's embedded webhook sink (PRD section 14): a single free-tier service has no
 * second container to receive webhook deliveries, so demo mode accepts them here and keeps the
 * last few for the console to show.
 *
 * <p>It is deliberately in-memory and bounded: the delivery log of record is the API's own
 * {@code webhook_deliveries} table, and this endpoint only proves that a signed delivery left the
 * process. A restart empties it. Bodies are truncated so a large payload cannot grow the heap.
 */
public class DemoWebhookSink {

    private static final int MAX_DELIVERIES = 50;
    private static final int MAX_BODY_CHARS = 4_096;

    private final Clock clock;
    private final ConcurrentLinkedDeque<Delivery> deliveries = new ConcurrentLinkedDeque<>();

    public DemoWebhookSink(Clock clock) {
        this.clock = clock;
    }

    /** Records one received delivery; the endpoint answers {@code 204} to the sender. */
    public void receive(String body, Map<String, String> headers) {
        String safeBody = body == null ? "" : body;
        if (safeBody.length() > MAX_BODY_CHARS) {
            safeBody = safeBody.substring(0, MAX_BODY_CHARS);
        }
        deliveries.addFirst(new Delivery(
                headers.get("webhook-id"),
                headers.get("webhook-timestamp"),
                headers.get("webhook-signature") != null,
                safeBody.getBytes(StandardCharsets.UTF_8).length,
                safeBody,
                Instant.now(clock).toString()));
        while (deliveries.size() > MAX_DELIVERIES) {
            deliveries.pollLast();
        }
    }

    /** Newest first, bounded. */
    public List<Delivery> recent() {
        return List.copyOf(deliveries);
    }

    /**
     * One received delivery. {@code signaturePresent} says the sender used the Standard Webhooks
     * headers; verification happens in the reference sink, not here.
     */
    public record Delivery(String webhookId, String webhookTimestamp, boolean signaturePresent, int bodyBytes,
            String body, String receivedAt) {
    }
}
