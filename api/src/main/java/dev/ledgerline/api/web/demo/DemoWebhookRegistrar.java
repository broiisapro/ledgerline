package dev.ledgerline.api.web.demo;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookEndpointService;
import java.util.List;

/**
 * Registers the embedded webhook sink for a demo epoch (issue #158). The hosted demo runs as one
 * service, so there is no second container to receive deliveries: each epoch registers an endpoint
 * on the service's own public origin that points back at {@code /demo/webhook-sink}. That makes the
 * dashboard's webhook page show real signed deliveries on a cold hosted demo without any manual
 * setup, and a reset epoch gets its own endpoint (and merchant) like every other object.
 *
 * <p>Registration goes through {@link WebhookEndpointService#create}, the same path a merchant uses:
 * the secret is minted there, stored AES-GCM encrypted, and the one-time return value is discarded.
 * The embedded sink verifies from that single stored copy, so there is no plaintext secret here.
 *
 * <p>The event list is the contract's {@code EventType} enum: the demo endpoint subscribes to every
 * event so the console shows whatever the flow produces.
 */
final class DemoWebhookRegistrar {

    private static final List<String> EVERY_EVENT_TYPE = List.of(
            "payment_intent.succeeded", "payment_intent.failed", "payment_intent.canceled",
            "refund.created", "refund.succeeded",
            "dispute.opened", "dispute.won", "dispute.lost",
            "payout.paid", "payout.failed",
            "endpoint.disabled", "reconciliation.completed");

    private final WebhookEndpointService endpoints;
    private final DemoPublicBaseUrl baseUrl;

    DemoWebhookRegistrar(WebhookEndpointService endpoints, DemoPublicBaseUrl baseUrl) {
        this.endpoints = endpoints;
        this.baseUrl = baseUrl;
    }

    /** One enabled endpoint for the epoch, subscribed to every event type. */
    void register(MerchantId merchant) {
        endpoints.create(merchant, baseUrl.sinkUrl(), EVERY_EVENT_TYPE, ApiVersion.LATEST);
    }
}
