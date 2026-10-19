package dev.ledgerline.api.payouts;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The {@code GET /v1/balances} answer: one row per currency the merchant holds a
 * {@code merchant_balance} account in, and the instant the rows were computed for (the request's
 * {@code as_of}, or now).
 */
public record MerchantBalanceReport(Instant asOf, List<MerchantBalance> balances) {

    public MerchantBalanceReport {
        Objects.requireNonNull(asOf, "asOf");
        balances = List.copyOf(Objects.requireNonNull(balances, "balances"));
    }
}
