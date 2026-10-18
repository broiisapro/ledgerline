package dev.ledgerline.api.ledger;

import dev.ledgerline.api.auth.MerchantCreated;
import dev.ledgerline.api.auth.MerchantCreatedListener;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * The chart of accounts of FR-1.1: every merchant gets one account per enabled currency for each
 * of the ledger's roles, in the same transaction that creates the merchant (decision K11).
 *
 * <p>{@code holds_contra} (decision K10) is the contra side of every encumbrance: a hold debits
 * the merchant's balance account and credits {@code holds_contra}, so it is a liability whose
 * normal balance grows with the encumbered funds it offsets.
 *
 * <p>The listener is idempotent: an account that already exists for the merchant's code and
 * currency is left alone, so re-provisioning can never fail on a duplicate.
 */
@Component
public class ChartOfAccounts implements MerchantCreatedListener {

    static final String MERCHANT_BALANCE = "merchant_balance";
    static final String PROCESSOR_RECEIVABLE = "processor_receivable";
    static final String FEE_REVENUE = "fee_revenue";
    static final String PROCESSOR_COST = "processor_cost";
    static final String PAYOUT_CLEARING = "payout_clearing";
    static final String FX_POSITION = "fx_position";
    static final String PLATFORM_EQUITY = "platform_equity";
    static final String HOLDS_CONTRA = "holds_contra";

    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;

    public ChartOfAccounts(MerchantLedgers ledgers, LedgerAccounts accounts) {
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
    }

    @Override
    public void merchantCreated(MerchantCreated event) {
        LedgerService ledger = ledgers.forMerchant(event.merchantId());
        for (CurrencyCode currency : event.currencies()) {
            ensure(ledger, event, currency, MERCHANT_BALANCE, AccountType.LIABILITY);
            ensure(ledger, event, currency, PROCESSOR_RECEIVABLE, AccountType.ASSET);
            ensure(ledger, event, currency, FEE_REVENUE, AccountType.REVENUE);
            ensure(ledger, event, currency, PROCESSOR_COST, AccountType.EXPENSE);
            ensure(ledger, event, currency, PAYOUT_CLEARING, AccountType.ASSET);
            ensure(ledger, event, currency, FX_POSITION, AccountType.ASSET);
            ensure(ledger, event, currency, PLATFORM_EQUITY, AccountType.EQUITY);
            ensure(ledger, event, currency, HOLDS_CONTRA, AccountType.LIABILITY);
        }
    }

    private void ensure(LedgerService ledger, MerchantCreated event, CurrencyCode currency, String code,
                        AccountType type) {
        if (accounts.findByCode(event.merchantId(), code, currency).isEmpty()) {
            ledger.createAccount(new NewAccount(code, type, currency, code, 0L, Map.of()));
        }
    }
}
