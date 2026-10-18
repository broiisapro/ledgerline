package dev.ledgerline.api.web.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.Balances;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** The contract's {@code Balances}: the three balances in normal-side presentation (FR-1.4). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LedgerBalancesResponse(String accountId, String currency, long postedMinor, long pendingMinor,
                                     long availableMinor, long version, OffsetDateTime asOf) {

    static LedgerBalancesResponse from(Account account, Balances balances) {
        return new LedgerBalancesResponse(account.id().value(), account.currency().name(), balances.posted(),
                balances.pending(), balances.available(), balances.version(),
                OffsetDateTime.ofInstant(balances.asOf(), ZoneOffset.UTC));
    }
}
