package dev.ledgerline.api.web.demo;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The demo's embedded webhook sink (PRD section 14, issue #134): {@code POST /demo/webhook-sink}
 * accepts a delivery without a session (a webhook sender has none) and {@code GET
 * /demo/webhook-sink/received} lists the last few for the operator, session-only.
 *
 * <p>It exists only in demo mode. The compose stack still uses {@code tools/webhook-sink}, which
 * verifies signatures with the reference library; this endpoint is what the hosted single-service
 * demo points its webhook endpoint at. Deliberately outside {@code /v1} and outside the committed
 * contract: it is demo tooling, like {@code /actuator}.
 */
@RestController
@RequestMapping("/demo/webhook-sink")
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
class DemoWebhookSinkController {

    private final DemoWebhookSink sink;

    DemoWebhookSinkController(DemoWebhookSink sink) {
        this.sink = sink;
    }

    /** Accepts one delivery and answers {@code 204}, exactly like a consumer that processed it. */
    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void receive(@RequestBody(required = false) byte[] body, HttpServletRequest request) {
        String text = body == null ? "" : new String(body, java.nio.charset.StandardCharsets.UTF_8);
        sink.receive(text, standardHeaders(request));
    }

    /** The bounded, newest-first delivery list. */
    @GetMapping("/received")
    DeliveryList received() {
        return new DeliveryList(sink.recent());
    }

    private static Map<String, String> standardHeaders(HttpServletRequest request) {
        Map<String, String> headers = new java.util.LinkedHashMap<>();
        for (String name : List.of("webhook-id", "webhook-timestamp", "webhook-signature")) {
            String value = request.getHeader(name);
            if (value != null) {
                headers.put(name.toLowerCase(Locale.ROOT), value);
            }
        }
        return headers;
    }

    /** The contract-free demo response shape. */
    record DeliveryList(List<DemoWebhookSink.Delivery> deliveries) {
    }
}
