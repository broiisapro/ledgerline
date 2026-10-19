package dev.ledgerline.api.payouts;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.LedgerHolds;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostingRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The merchant balances of FR-1.4 (issue #91): per currency, pending / posted / available in
 * normal-side presentation, with an inclusive {@code as_of} read (FR-1.7). The clock is moved by
 * hand, so the point-in-time boundary is asserted without sleeping.
 */
@AutoConfigureMockMvc
class MerchantBalancesIT extends PostgresIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class PayoutClockConfiguration {

        @Bean
        @Primary
        PayoutTestClock payoutTestClock() {
            return new PayoutTestClock(Instant.parse("2026-10-17T12:00:00Z"));
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private LedgerHolds holds;

    @Autowired
    private PayoutTestClock clock;

    private AuthTestSupport.NewMerchant merchant;
    private Account reserve;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
        reserve = ledgers.forMerchant(merchant.merchantId()).createAccount(new NewAccount("reserve",
                AccountType.ASSET, CurrencyCode.CAD, "reserve"));
        Account equity = ledgers.forMerchant(merchant.merchantId()).createAccount(new NewAccount("opening_equity",
                AccountType.EQUITY, CurrencyCode.CAD, "equity"));
        ledgers.forMerchant(merchant.merchantId()).post(new EntryRequest(EntryType.OPENING, "fund the reserve",
                List.of(new PostingRequest(reserve.id(), 1_000_000, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(equity.id(), -1_000_000, CurrencyCode.CAD, Layer.POSTED))));
    }

    @Test
    void aNewMerchantReadsZeroInEveryCurrency() throws Exception {
        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.as_of").exists())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].currency").value("CAD"))
                .andExpect(jsonPath("$.data[0].pending_minor").value(0))
                .andExpect(jsonPath("$.data[0].posted_minor").value(0))
                .andExpect(jsonPath("$.data[0].available_minor").value(0))
                .andExpect(jsonPath("$.data[1].currency").value("USD"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void encumberedFundsLowerAvailabilityButNotPosted() throws Exception {
        fund(10_000, CurrencyCode.CAD);
        Account balance = requireAccount(MerchantBalances.MERCHANT_BALANCE_CODE, CurrencyCode.CAD);
        holds.place(merchant.merchantId(), balance.id(), 2_000, CurrencyCode.CAD, Optional.empty(),
                "payout hold");

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].currency").value("CAD"))
                .andExpect(jsonPath("$.data[0].posted_minor").value(10_000))
                .andExpect(jsonPath("$.data[0].pending_minor").value(10_000))
                .andExpect(jsonPath("$.data[0].available_minor").value(8_000))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void pendingFundsNeverCountAsAvailable() throws Exception {
        // a PENDING-layer capture: the money is visible as pending but not payable yet
        Account receivable = requireAccount("processor_receivable", CurrencyCode.CAD);
        Account balance = requireAccount(MerchantBalances.MERCHANT_BALANCE_CODE, CurrencyCode.CAD);
        ledgers.forMerchant(merchant.merchantId()).post(new EntryRequest(EntryType.PAYMENT_CAPTURE,
                "pending capture", List.of(
                        new PostingRequest(receivable.id(), 12_500, CurrencyCode.CAD, Layer.PENDING),
                        new PostingRequest(balance.id(), -12_500, CurrencyCode.CAD, Layer.PENDING))));

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].posted_minor").value(0))
                .andExpect(jsonPath("$.data[0].pending_minor").value(12_500))
                .andExpect(jsonPath("$.data[0].available_minor").value(0));
    }

    @Test
    void asOfSeesOnlyEntriesEffectiveByThen() throws Exception {
        fund(10_000, CurrencyCode.CAD);
        String halfHourLater = "2026-10-17T12:30:00Z";

        clock.advance(Duration.ofHours(1));
        fund(5_000, CurrencyCode.CAD);

        mockMvc.perform(get("/v1/balances")
                        .param("as_of", halfHourLater)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.as_of").value(halfHourLater))
                .andExpect(jsonPath("$.data[0].posted_minor").value(10_000))
                .andExpect(jsonPath("$.data[0].available_minor").value(10_000))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/balances")
                        .param("as_of", "2026-10-17T14:00:00Z")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].posted_minor").value(15_000));

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].posted_minor").value(15_000));
    }

    @Test
    void anotherMerchantsBalancesStayAtZero() throws Exception {
        fund(10_000, CurrencyCode.CAD);
        AuthTestSupport.NewMerchant other = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/balances")
                        .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].posted_minor").value(0))
                .andExpect(jsonPath("$.data[1].posted_minor").value(0));
    }

    private void fund(long amountMinor, CurrencyCode currency) {
        Account balance = requireAccount(MerchantBalances.MERCHANT_BALANCE_CODE, currency);
        Account source = currency == CurrencyCode.CAD ? reserve
                : ledgers.forMerchant(merchant.merchantId()).createAccount(new NewAccount("reserve",
                        AccountType.ASSET, currency, "reserve"));
        ledgers.forMerchant(merchant.merchantId()).post(new EntryRequest(EntryType.OPENING, "fund the balance",
                List.of(new PostingRequest(source.id(), amountMinor, currency, Layer.POSTED),
                        new PostingRequest(balance.id(), -amountMinor, currency, Layer.POSTED))));
    }

    private Account requireAccount(String code, CurrencyCode currency) {
        return accounts.findByCode(merchant.merchantId(), code, currency)
                .orElseThrow(() -> new IllegalStateException("no " + code + " account in " + currency));
    }
}
