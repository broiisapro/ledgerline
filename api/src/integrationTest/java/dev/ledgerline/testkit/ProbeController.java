package dev.ledgerline.testkit;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.MerchantScope;
import dev.ledgerline.api.common.MerchantId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only controller that exposes what the authentication layer resolved, because the real
 * endpoints that use {@link CurrentMerchant} and {@link MerchantScope} arrive with later issues.
 *
 * <p>Lives outside {@code dev.ledgerline.api} so the application's component scan never sees it;
 * integration tests register it explicitly as a bean. Both paths sit under {@code /v1/test/**}, so
 * they require authentication exactly like every other {@code /v1} path.
 */
@RestController
public class ProbeController {

    private final CurrentMerchant currentMerchant;

    public ProbeController(CurrentMerchant currentMerchant) {
        this.currentMerchant = currentMerchant;
    }

    @GetMapping("/v1/test/probe")
    public Map<String, Object> probe() {
        return Map.of(
                "merchant_id", currentMerchant.require().value(),
                "api_version", currentMerchant.apiVersion().value());
    }

    @GetMapping("/v1/test/scope/{merchantId}")
    public Map<String, Object> scope(@PathVariable String merchantId) {
        return Map.of("owned", MerchantScope.notFoundUnlessOwned(
                currentMerchant.require(), MerchantId.of(merchantId), "value"));
    }
}
