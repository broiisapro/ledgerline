package dev.ledgerline.api.web.balances;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.payouts.MerchantBalance;
import dev.ledgerline.api.payouts.MerchantBalanceReport;
import dev.ledgerline.api.payouts.MerchantBalances;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The merchant balances surface (FR-1.4): {@code GET /v1/balances} returns the pending, posted and
 * available balances of the merchant's {@code merchant_balance} account per currency, in
 * normal-side presentation. With {@code as_of} the rows are computed from the postings up to that
 * inclusive instant (FR-1.7).
 */
@RestController
@RequestMapping("/v1/balances")
public class BalancesController {

    private final MerchantBalances balances;
    private final CurrentMerchant currentMerchant;

    public BalancesController(MerchantBalances balances, CurrentMerchant currentMerchant) {
        this.balances = balances;
        this.currentMerchant = currentMerchant;
    }

    /** {@code GET /v1/balances}; {@code as_of} is optional and RFC 3339. */
    @GetMapping
    public MerchantBalancesResponse get(@RequestParam(name = "as_of", required = false) Instant asOf) {
        MerchantBalanceReport report = balances.report(currentMerchant.require(), Optional.ofNullable(asOf));
        return new MerchantBalancesResponse(OffsetDateTime.ofInstant(report.asOf(), ZoneOffset.UTC),
                report.balances().stream().map(MerchantBalanceEntry::from).toList());
    }

    /** The contract's {@code MerchantBalances}. */
    public record MerchantBalancesResponse(OffsetDateTime asOf, List<MerchantBalanceEntry> data) {
    }

    /** The contract's {@code MerchantBalanceEntry}. */
    public record MerchantBalanceEntry(String currency, long pendingMinor, long postedMinor, long availableMinor) {

        static MerchantBalanceEntry from(MerchantBalance balance) {
            return new MerchantBalanceEntry(balance.currency().name(), balance.pendingMinor(),
                    balance.postedMinor(), balance.availableMinor());
        }
    }
}
