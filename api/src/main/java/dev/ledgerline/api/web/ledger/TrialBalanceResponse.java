package dev.ledgerline.api.web.ledger;

import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Totals;
import dev.ledgerline.core.TrialBalance;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The contract's {@code TrialBalance}: one row per currency and layer, every net zero (FR-1.8). */
public record TrialBalanceResponse(OffsetDateTime asOf, boolean balanced, List<Row> rows) {

    static TrialBalanceResponse from(TrialBalance trialBalance, Instant asOf) {
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<dev.ledgerline.core.CurrencyCode, Map<Layer, Totals>> byCurrency
                : trialBalance.byCurrency().entrySet()) {
            for (Map.Entry<Layer, Totals> byLayer : byCurrency.getValue().entrySet()) {
                Totals totals = byLayer.getValue();
                rows.add(new Row(byCurrency.getKey().name(), byLayer.getKey().name(), totals.debits(),
                        totals.credits(), totals.net()));
            }
        }
        return new TrialBalanceResponse(OffsetDateTime.ofInstant(asOf, ZoneOffset.UTC), trialBalance.balanced(),
                List.copyOf(rows));
    }

    /** The contract's {@code TrialBalanceRow}. */
    public record Row(String currency, String layer, long debitsMinor, long creditsMinor, long netMinor) {
    }
}
