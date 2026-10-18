package dev.ledgerline.api.payouts;

import static dev.ledgerline.db.jooq.Tables.ACCOUNTS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.LedgerService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/**
 * Merchant balances (FR-1.4): the merchant's {@code merchant_balance} account in every currency it
 * holds, presented pending / posted / available. It is a read of the ledger's balance projection
 * and, with {@code as_of}, of the postings up to that instant (FR-1.7 boundary is inclusive), so it
 * goes through {@link LedgerService#balances} and {@link LedgerService#balancesAsOf} — the one
 * place balances are turned into normal-side presentation.
 */
@Component
public class MerchantBalances {

    /** The chart-of-accounts code of the account these balances present (FR-1.1). */
    public static final String MERCHANT_BALANCE_CODE = "merchant_balance";

    private final DSLContext dsl;
    private final MerchantLedgers ledgers;
    private final Clock clock;

    public MerchantBalances(DSLContext dsl, MerchantLedgers ledgers, Clock clock) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The merchant's balance rows, sorted by currency; {@code asOf} empty means right now. */
    public MerchantBalanceReport report(MerchantId merchant, Optional<Instant> asOf) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(asOf, "asOf");
        LedgerService ledger = ledgers.forMerchant(merchant);
        List<MerchantBalance> balances = new ArrayList<>();
        for (BalanceAccount account : balanceAccounts(merchant)) {
            Balances values = asOf.isPresent()
                    ? ledger.balancesAsOf(account.id(), asOf.get())
                    : ledger.balances(account.id());
            balances.add(new MerchantBalance(account.currency(), values.pending(), values.posted(),
                    values.available()));
        }
        return new MerchantBalanceReport(asOf.orElseGet(clock::instant), balances);
    }

    private List<BalanceAccount> balanceAccounts(MerchantId merchant) {
        return dsl.select(ACCOUNTS.ID, ACCOUNTS.CURRENCY)
                .from(ACCOUNTS)
                .where(ACCOUNTS.MERCHANT_ID.eq(merchant.value())
                        .and(ACCOUNTS.CODE.eq(MERCHANT_BALANCE_CODE)))
                .orderBy(ACCOUNTS.CURRENCY)
                .fetch(record -> new BalanceAccount(new AccountId(record.get(ACCOUNTS.ID)),
                        CurrencyCode.valueOf(record.get(ACCOUNTS.CURRENCY))));
    }

    /** One account the report presents, read in one query so the row order is the currency order. */
    private record BalanceAccount(AccountId id, CurrencyCode currency) {
    }
}
