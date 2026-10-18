package dev.ledgerline.api.web.webhooks;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookEndpointService;
import dev.ledgerline.api.webhooks.WebhookEndpointService.StoredDelivery;
import dev.ledgerline.api.webhooks.WebhookEndpointService.StoredEndpoint;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Webhook endpoint management (FR-1.20, the contract's {@code /v1/webhook_endpoints}).
 *
 * <p>Creating an endpoint answers with its {@code whsec_} signing secret exactly once; everything
 * after that shows the endpoint without it. Both bearer keys and dashboard sessions authenticate
 * here (decision K14), and every lookup is merchant-scoped, so another merchant's id is a
 * {@code 404}.
 */
@RestController
@RequestMapping("/v1/webhook_endpoints")
public class WebhookEndpointsController {

    /** The contract's {@code EventType} enum. */
    static final Set<String> EVENT_TYPES = Set.of(
            "payment_intent.succeeded", "payment_intent.failed", "payment_intent.canceled",
            "refund.created", "refund.succeeded",
            "dispute.opened", "dispute.won", "dispute.lost",
            "payout.paid", "payout.failed",
            "endpoint.disabled", "reconciliation.completed");

    private final WebhookEndpointService endpoints;
    private final CurrentMerchant currentMerchant;

    public WebhookEndpointsController(WebhookEndpointService endpoints, CurrentMerchant currentMerchant) {
        this.endpoints = endpoints;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/webhook_endpoints}; 201 with the secret, shown only here. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public StoredEndpoint create(@Valid @RequestBody CreateRequest request) {
        requireHttpsUrl(request.url());
        requireEventTypes(request.enabledEvents());
        ApiVersion version = request.apiVersion() == null || request.apiVersion().isBlank()
                ? currentMerchant.apiVersion()
                : ApiVersion.require(request.apiVersion());
        return endpoints.create(currentMerchant.require(), request.url(), List.copyOf(request.enabledEvents()), version);
    }

    /** {@code GET /v1/webhook_endpoints}; newest first, cursor-paged. */
    @GetMapping
    public EndpointList list(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<StoredEndpoint> page = endpoints.list(currentMerchant.require(), cursor, limit);
        return new EndpointList(page.items(), page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/webhook_endpoints/{id}}; never carries the secret. */
    @GetMapping("/{id}")
    public StoredEndpoint get(@PathVariable String id) {
        return endpoints.get(currentMerchant.require(), id);
    }

    /** {@code PATCH /v1/webhook_endpoints/{id}}; updates the url, subscriptions or enabled flag. */
    @PatchMapping("/{id}")
    public StoredEndpoint update(@PathVariable String id, @Valid @RequestBody UpdateRequest request) {
        if (request.url() != null) {
            requireHttpsUrl(request.url());
        }
        if (request.enabledEvents() != null) {
            requireEventTypes(request.enabledEvents());
        }
        return endpoints.update(currentMerchant.require(), id, request.url(),
                request.enabledEvents() == null ? null : List.copyOf(request.enabledEvents()), request.enabled());
    }

    /** {@code GET /v1/webhook_endpoints/{id}/deliveries}; newest first, with every attempt. */
    @GetMapping("/{id}/deliveries")
    public DeliveryList deliveries(@PathVariable String id,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<StoredDelivery> page = endpoints.deliveries(currentMerchant.require(), id, status, cursor, limit);
        return new DeliveryList(page.items(), page.next().map(Cursor::value).orElse(null));
    }

    static void requireHttpsUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("url must be a valid absolute URI");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new IllegalArgumentException("url must be an absolute https URL");
        }
    }

    static void requireEventTypes(List<String> enabledEvents) {
        for (String type : enabledEvents) {
            if (!EVENT_TYPES.contains(type)) {
                throw new IllegalArgumentException("unknown event type: " + type);
            }
        }
    }

    /** The contract's {@code CreateWebhookEndpointRequest}. */
    public record CreateRequest(@NotBlank String url, @NotEmpty List<String> enabledEvents, String apiVersion) {
    }

    /** The contract's {@code UpdateWebhookEndpointRequest}; every field is optional. */
    public record UpdateRequest(String url, List<String> enabledEvents, Boolean enabled) {
    }

    /** The contract's {@code WebhookEndpointList}. */
    public record EndpointList(List<StoredEndpoint> data, String nextCursor) {
    }

    /** The contract's {@code WebhookDeliveryList}. */
    public record DeliveryList(List<StoredDelivery> data, String nextCursor) {
    }
}
