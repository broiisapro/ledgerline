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
 * <p>Every delivery is checked against the Standard Webhooks signature of the endpoint that sent it
 * (issue #158, FR-1.20): {@link DemoWebhookVerifier} resolves the endpoint from the {@code webhook-id}
 * delivery row, decrypts the single stored secret and verifies the exact bytes sent, with the
 * signer's constant-time comparison and five-minute tolerance on the demo clock. A hand-made POST
 * that names no delivery to this sink is accepted and recorded {@code verified=false}, so the sink
 * never rejects a sender and never claims authenticity it cannot prove.
 *
 * <p>It is deliberately in-memory and bounded: the delivery log of record is the API's own
 * {@code webhook_deliveries} table, and this endpoint only proves that a signed delivery left the
 * process. A restart empties it. Bodies are truncated so a large payload cannot grow the heap.
 */
public class DemoWebhookSink {

    private static final int MAX_DELIVERIES = 50;
    private static final int MAX_BODY_CHARS = 4_096;

    private final Clock clock;
    private final DemoWebhookVerifier verifier;
    private final ConcurrentLinkedDeque<Delivery> deliveries = new ConcurrentLinkedDeque<>();

    public DemoWebhookSink(Clock clock, DemoWebhookVerifier verifier) {
        this.clock = clock;
        this.verifier = verifier;
    }

    /** Records one received delivery; the endpoint answers {@code 204} to the sender. */
    public void receive(byte[] body, Map<String, String> headers) {
        byte[] received = body == null ? new byte[0] : body;
        String signature = headers.get("webhook-signature");
        // verify the bytes exactly as sent, before the retained copy is truncated
        boolean verified = verifier.verify(headers.get("webhook-id"), headers.get("webhook-timestamp"),
                signature, received);
        String text = new String(received, StandardCharsets.UTF_8);
        if (text.length() > MAX_BODY_CHARS) {
            text = text.substring(0, MAX_BODY_CHARS);
        }
        deliveries.addFirst(new Delivery(
                headers.get("webhook-id"),
                headers.get("webhook-timestamp"),
                signature != null,
                verified,
                received.length,
                text,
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
     * headers; {@code verified} says the signature matched the endpoint's stored secret.
     */
    public record Delivery(String webhookId, String webhookTimestamp, boolean signaturePresent, boolean verified,
            int bodyBytes, String body, String receivedAt) {
    }
}
