package dev.ledgerline.api.idempotency;

import dev.ledgerline.api.common.MerchantId;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The managed-mode half of FR-1.18 (decision K12): a handler annotated
 * {@link IdempotencyManaged} runs its own transactions and, from its final one, hands the response
 * to {@link #complete(ResponseEntity)}. The response is rendered to bytes, stored with the key
 * inside that transaction — effect and stored response commit together — and the bytes are
 * returned for the handler to send.
 *
 * <p>Request-scoped: the filter sets the claim on the request before invoking the handler, and
 * {@link #merchant()} / {@link #key()} read it. Calling {@code complete} outside a transaction
 * fails, because the store's {@code complete} is {@code MANDATORY}.
 */
@Component
@RequestScope
public class IdempotencyContext {

    static final String ATTRIBUTE = IdempotencyContext.class.getName() + ".claim";

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final HttpServletRequest request;
    private final IdempotencyStore store;

    public IdempotencyContext(HttpServletRequest request, IdempotencyStore store) {
        this.request = request;
        this.store = store;
    }

    /** The authenticated merchant the claim belongs to. */
    public MerchantId merchant() {
        return claim().merchant;
    }

    /** The request's {@code Idempotency-Key}. */
    public String key() {
        return claim().key;
    }

    /**
     * Renders, stores and returns the response; call this inside the handler's final transaction,
     * immediately before returning the result.
     */
    public ResponseEntity<byte[]> complete(ResponseEntity<?> response) {
        ManagedClaim claim = claim();
        byte[] body = response.getBody() instanceof byte[] bytes ? bytes : JSON.writeValueAsBytes(response.getBody());
        StoredResponse stored = new StoredResponse(response.getStatusCode().value(),
                IdempotencyHeaders.allowed(flatHeaders(response.getHeaders())), body);
        if (stored.status() < 500) {
            store.complete(claim.merchant, claim.key, stored);
            claim.completed = true;
        }
        return ResponseEntity.status(response.getStatusCode())
                .headers(response.getHeaders())
                .body(body);
    }

    private ManagedClaim claim() {
        Object attribute = request.getAttribute(ATTRIBUTE);
        if (attribute instanceof ManagedClaim claim) {
            return claim;
        }
        throw new IllegalStateException(
                "this request was not dispatched through the idempotency filter in managed mode");
    }

    private static Map<String, List<String>> flatHeaders(HttpHeaders headers) {
        return new java.util.LinkedHashMap<>(headers.asMultiValueMap());
    }

    /** The mutable per-request claim state shared between the filter and this context. */
    static final class ManagedClaim {

        final MerchantId merchant;
        final String key;
        volatile boolean completed;

        ManagedClaim(MerchantId merchant, String key) {
            this.merchant = merchant;
            this.key = key;
        }
    }
}
