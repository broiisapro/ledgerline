package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.auth.MerchantCreated;
import dev.ledgerline.api.ledger.ChartOfAccounts;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The ledger accounts HTTP surface (FR-1.1, FR-1.4, FR-1.7): the provisioned chart of accounts,
 * creation, listing, lookup, and the three balances with their inclusive {@code as_of}. Every
 * exchange is validated against the committed contract.
 */
@AutoConfigureMockMvc
class LedgerAccountsIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ChartOfAccounts chartOfAccounts;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant(CurrencyCode.CAD, CurrencyCode.USD);
    }

    @Test
    void provisioningCreatesTheChartOfAccountsForEveryEnabledCurrency() throws Exception {
        MvcResult listed = mockMvc.perform(get("/v1/ledger/accounts").param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andReturn();

        List<Map<String, Object>> accounts = JsonPath.read(listed.getResponse().getContentAsString(), "$.data");
        assertEquals(16, accounts.size(), "eight accounts for each of CAD and USD");
        assertAccount(accounts, "merchant_balance", "CAD", "LIABILITY", "credit");
        assertAccount(accounts, "processor_receivable", "CAD", "ASSET", "debit");
        assertAccount(accounts, "fee_revenue", "CAD", "REVENUE", "credit");
        assertAccount(accounts, "processor_cost", "CAD", "EXPENSE", "debit");
        assertAccount(accounts, "payout_clearing", "CAD", "ASSET", "debit");
        assertAccount(accounts, "fx_position", "CAD", "ASSET", "debit");
        assertAccount(accounts, "platform_equity", "CAD", "EQUITY", "credit");
        assertAccount(accounts, "holds_contra", "CAD", "LIABILITY", "credit");
        assertAccount(accounts, "merchant_balance", "USD", "LIABILITY", "credit");
        assertAccount(accounts, "holds_contra", "USD", "LIABILITY", "credit");

        chartOfAccounts.merchantCreated(new MerchantCreated(merchant.merchantId(), "again", List.of(CurrencyCode.CAD)));

        mockMvc.perform(get("/v1/ledger/accounts").param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(16));
    }

    @Test
    void createReturnsTheAccountAndItAppearsInTheFilteredList() throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/ledger/accounts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"ASSET","currency":"CAD","name":"reserve",
                                 "overdraft_limit_minor":500,"metadata":{"purpose":"tax"}}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.id", matchesPattern("^acct_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.merchant_id").value(merchant.merchantId().value()))
                .andExpect(jsonPath("$.type").value("ASSET"))
                .andExpect(jsonPath("$.normal_side").value("debit"))
                .andExpect(jsonPath("$.currency").value("CAD"))
                .andExpect(jsonPath("$.name").value("reserve"))
                .andExpect(jsonPath("$.overdraft_limit_minor").value(500))
                .andExpect(jsonPath("$.metadata.purpose").value("tax"))
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(ContractValidation.valid())
                .andReturn();
        String accountId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/ledger/accounts").param("currency", "CAD").param("type", "ASSET")
                        .param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id=='" + accountId + "')]").exists())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void duplicateNameInTheSameCurrencyIsA400() throws Exception {
        String body = """
                {"type":"ASSET","currency":"CAD","name":"reserve"}
                """;
        mockMvc.perform(post("/v1/ledger/accounts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/v1/ledger/accounts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void getAndBalancesRoundTripAndAnotherMerchantsAccountIsA404() throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/ledger/accounts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"ASSET\",\"currency\":\"CAD\",\"name\":\"reserve\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String accountId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/ledger/accounts/{id}", accountId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(accountId))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", accountId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account_id").value(accountId))
                .andExpect(jsonPath("$.currency").value("CAD"))
                .andExpect(jsonPath("$.posted_minor").value(0))
                .andExpect(jsonPath("$.pending_minor").value(0))
                .andExpect(jsonPath("$.available_minor").value(0))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.as_of").exists())
                .andExpect(ContractValidation.valid());

        AuthTestSupport.NewMerchant other = auth.newMerchant();
        mockMvc.perform(get("/v1/ledger/accounts/{id}", accountId)
                        .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());
        mockMvc.perform(get("/v1/ledger/accounts/{id}", "acct_" + "z".repeat(26))
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void balancesAsOfUsesTheInclusiveBoundary() throws Exception {
        String source = createAccount("source", "ASSET", "CAD");
        String equity = accountId("platform_equity", "CAD");
        MvcResult entry = mockMvc.perform(post("/v1/ledger/entries")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"OPENING","description":"fund","postings":[
                                  {"account_id":"%s","amount_minor":1000,"currency":"CAD","layer":"POSTED"},
                                  {"account_id":"%s","amount_minor":-1000,"currency":"CAD","layer":"POSTED"}]}
                                """.formatted(source, equity)))
                .andExpect(status().isCreated())
                .andReturn();
        String effectiveAt = JsonPath.read(entry.getResponse().getContentAsString(), "$.effective_at");
        Instant at = Instant.parse(effectiveAt);

        MvcResult asOf = mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", source)
                        .param("as_of", at.toString())
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.posted_minor").value(1000))
                .andExpect(ContractValidation.valid())
                .andReturn();
        assertEquals(at, Instant.parse(JsonPath.read(asOf.getResponse().getContentAsString(), "$.as_of")),
                "the report is stamped with the requested instant");
        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", source)
                        .param("as_of", at.minusNanos(1000).toString())
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.posted_minor").value(0))
                .andExpect(ContractValidation.valid());
    }

    private String accountId(String name, String currency) throws Exception {
        MvcResult listed = mockMvc.perform(get("/v1/ledger/accounts").param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> accounts = JsonPath.read(listed.getResponse().getContentAsString(), "$.data");
        return (String) accounts.stream()
                .filter(account -> name.equals(account.get("name")) && currency.equals(account.get("currency")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no account named " + name + " in " + currency))
                .get("id");
    }

    private String createAccount(String name, String type, String currency) throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/ledger/accounts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"" + type + "\",\"currency\":\"" + currency + "\",\"name\":\""
                                + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(created.getResponse().getContentAsString(), "$.id");
    }

    private static void assertAccount(List<Map<String, Object>> accounts, String name, String currency, String type,
            String normalSide) {
        boolean found = accounts.stream().anyMatch(account -> name.equals(account.get("name"))
                && currency.equals(account.get("currency")) && type.equals(account.get("type"))
                && normalSide.equals(account.get("normal_side")));
        assertTrue(found, "expected " + name + " " + currency + " " + type + " " + normalSide);
    }

    private static String idempotencyKey() {
        return "ik_" + UUID.randomUUID();
    }
}
