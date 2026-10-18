package dev.ledgerline.api.web.webhooks;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.webhooks.WebhookEndpointService;
import dev.ledgerline.api.webhooks.WebhookEndpointService.StoredDelivery;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/webhook_deliveries/{id}/retry} (FR-1.20): queues another attempt of a failed (or
 * already delivered) delivery. The event id, and therefore the {@code webhook-id} the receiver
 * dedupes on, does not change.
 */
@RestController
public class WebhookDeliveriesController {

    private final WebhookEndpointService endpoints;
    private final CurrentMerchant currentMerchant;

    public WebhookDeliveriesController(WebhookEndpointService endpoints, CurrentMerchant currentMerchant) {
        this.endpoints = endpoints;
        this.currentMerchant = currentMerchant;
    }

    /** 202 with the queued delivery; a delivery that is already pending is a 409. */
    @PostMapping("/v1/webhook_deliveries/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public StoredDelivery retry(@PathVariable String id) {
        return endpoints.retry(currentMerchant.require(), id);
    }
}
