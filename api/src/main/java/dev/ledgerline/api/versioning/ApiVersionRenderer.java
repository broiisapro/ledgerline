package dev.ledgerline.api.versioning;

import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Applies the {@link ResponseTransformer} chain to a canonical (LATEST) object (FR-1.21).
 *
 * <p>This is the one place the chain is evaluated, so the HTTP response advice and non-HTTP callers
 * — {@code WebhookEnvelopeRenderer} renders webhook envelopes with it — produce byte-identical
 * representations for the same input and target version. The chain is walked newest to oldest,
 * applying every transformer whose {@code from} is newer than the target and whose {@code to} is at
 * or newer than it; with one transformer per adjacent pair, that is exactly the path from LATEST
 * down to the target.
 *
 * <p>The canonical tree is deep-copied before transforming, so callers keep their input and no
 * transformer can mutate shared state.
 */
@Component
public class ApiVersionRenderer {

    private final List<ResponseTransformer> transformers;

    public ApiVersionRenderer(List<ResponseTransformer> transformers) {
        this.transformers = transformers.stream()
                .sorted(Comparator.comparing(ResponseTransformer::from).reversed())
                .toList();
    }

    /**
     * Renders one canonical object (or list) at {@code target}. {@code objectType} is the
     * contract's schema name ({@code "PaymentIntent"}, …) so a transformer can specialise; the
     * current transformer works structurally and does not need it.
     */
    public JsonNode render(String objectType, JsonNode canonical, ApiVersion target) {
        JsonNode rendered = canonical.deepCopy();
        for (ResponseTransformer transformer : transformers) {
            if (transformer.from().compareTo(target) > 0 && transformer.to().compareTo(target) >= 0) {
                rendered = transformer.down(objectType, rendered);
            }
        }
        return rendered;
    }
}
