package dev.ledgerline.testkit;

import dev.ledgerline.api.auth.NotFoundException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only controller for versioning tests: it returns the contract's own PaymentIntent example
 * (issue #21) so the HTTP path can be compared with {@code ApiVersionRenderer} output before the
 * real payments endpoints exist (Epic 04).
 *
 * <p>Lives outside {@code dev.ledgerline.api} so the application's component scan never sees it;
 * integration tests register it explicitly as a bean.
 */
@RestController
public class VersionProbeController {

    /** The spec's {@code getPaymentIntent} 200 example, exactly as {@code openapi/ledgerline.yaml} carries it. */
    public static Map<String, Object> canonicalPaymentIntent() {
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("id", "pi_12cn5n7129d5cck25fqxdzjrzw");
        intent.put("merchant_id", "mch_v6ptrh4c51w9y14ybax0hxdgzg");
        intent.put("amount_minor", 10000);
        intent.put("currency", "CAD");
        intent.put("description", "Order");
        intent.put("state", "succeeded");
        Map<String, Object> paymentMethod = new LinkedHashMap<>();
        paymentMethod.put("brand", "visa");
        paymentMethod.put("last4", "4242");
        paymentMethod.put("exp_month", 12);
        paymentMethod.put("exp_year", 2028);
        intent.put("payment_method", paymentMethod);
        intent.put("processor_ref", "ch_9f2b71c4");
        Map<String, Object> refunds = new LinkedHashMap<>();
        refunds.put("total_minor", 2500);
        refunds.put("count", 1);
        intent.put("refunds", refunds);
        intent.put("metadata", Map.of("order_id", "1042"));
        intent.put("created_at", "2026-10-17T14:03:21Z");
        intent.put("updated_at", "2026-10-17T14:06:00Z");
        return intent;
    }

    @GetMapping("/v1/test/version/payment-intent")
    public Map<String, Object> paymentIntent() {
        return canonicalPaymentIntent();
    }

    @GetMapping("/v1/test/version/payment-intents")
    public Map<String, Object> paymentIntents() {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("data", List.of(canonicalPaymentIntent(), canonicalPaymentIntent()));
        page.put("next_cursor", null);
        return page;
    }

    @GetMapping("/v1/test/version/failure")
    public Map<String, Object> failure() {
        throw new NotFoundException("No such object for this merchant.");
    }
}
