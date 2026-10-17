package dev.ledgerline.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The trial balance (FR-1.8): per currency and layer, the sum of debits, the sum of credits and
 * the net. Every net is zero at every point in time.
 */
public record TrialBalance(Map<CurrencyCode, Map<Layer, Totals>> byCurrency) {

    public static final TrialBalance EMPTY = new TrialBalance(Map.of());

    public TrialBalance {
        Objects.requireNonNull(byCurrency, "byCurrency");
        var copy = new LinkedHashMap<CurrencyCode, Map<Layer, Totals>>();
        byCurrency.forEach((currency, layers) -> copy.put(currency, Map.copyOf(layers)));
        byCurrency = Map.copyOf(copy);
    }

    /** Totals for one currency and layer; {@link Totals#ZERO} when nothing was posted. */
    public Totals totals(CurrencyCode currency, Layer layer) {
        return byCurrency.getOrDefault(currency, Map.of()).getOrDefault(layer, Totals.ZERO);
    }

    /** True when every currency and layer nets to zero, which is the ledger's central invariant. */
    public boolean balanced() {
        return byCurrency.values().stream()
                .flatMap(layers -> layers.values().stream())
                .allMatch(totals -> totals.net() == 0);
    }

    public boolean isEmpty() {
        return byCurrency.isEmpty();
    }
}
