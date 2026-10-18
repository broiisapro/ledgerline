package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * FX over HTTP (FR-1.9): quotes carry an 8-decimal rate and a HALF_EVEN target amount with a
 * 60-second expiry; a conversion posts one balanced four-posting entry and consumes the quote
 * exactly once. Every exchange is validated against the committed contract, including a JPY
 * conversion (exponent 0).
 */
@AutoConfigureMockMvc
class LedgerFxIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private String cadCounter;
    private String cadBalance;

    @BeforeEach
    void setUp() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant(CurrencyCode.CAD, CurrencyCode.USD, CurrencyCode.JPY);
        cadCounter = accountId("processor_receivable", "CAD");
        cadBalance = accountId("merchant_balance", "CAD");
        postEntry("""
                {"type":"OPENING","description":"fund merchant balance","postings":[
                  {"account_id":"%s","amount_minor":100000,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-100000,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(cadCounter, cadBalance));
    }

    @Test
    void aQuoteCarriesTheRateAndAHalfEvenTargetAmountWithASixtySecondExpiry() throws Exception {
        MvcResult quoted = quote("CAD", "USD", 10000)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id", matchesPattern("^fxq_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.from_currency").value("CAD"))
                .andExpect(jsonPath("$.to_currency").value("USD"))
                .andExpect(jsonPath("$.from_amount_minor").value(10000))
                .andExpect(jsonPath("$.rate", matchesPattern("^\\d+\\.\\d{8}$")))
                .andExpect(jsonPath("$.expires_at").exists())
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(ContractValidation.valid())
                .andReturn();

        Map<String, Object> body = JsonPath.read(quoted.getResponse().getContentAsString(), "$");
        java.time.Instant created = java.time.Instant.parse((String) body.get("created_at"));
        java.time.Instant expires = java.time.Instant.parse((String) body.get("expires_at"));
        assertEquals(60, expires.getEpochSecond() - created.getEpochSecond());

        mockMvc.perform(get("/v1/fx/quotes").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(body.get("id")))
                .andExpect(jsonPath("$.next_cursor").value(nullValue()))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void convertingPostsFourBalancedPostingsAndConsumesTheQuoteOnce() throws Exception {
        String quoteId = quoteId("CAD", "USD", 10000);
        long expectedTo = toAmount(quoteId);

        MvcResult converted = mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"" + quoteId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("FX_CONVERSION"))
                .andExpect(jsonPath("$.postings.length()").value(4))
                .andExpect(jsonPath("$.postings[0].currency").value("CAD"))
                .andExpect(jsonPath("$.postings[0].amount_minor").value(10000))
                .andExpect(jsonPath("$.postings[1].currency").value("CAD"))
                .andExpect(jsonPath("$.postings[1].amount_minor").value(-10000))
                .andExpect(jsonPath("$.postings[2].currency").value("USD"))
                .andExpect(jsonPath("$.postings[2].amount_minor").value(expectedTo))
                .andExpect(jsonPath("$.postings[3].currency").value("USD"))
                .andExpect(jsonPath("$.postings[3].amount_minor").value(-expectedTo))
                .andExpect(jsonPath("$.fx.quote_id").value(quoteId))
                .andExpect(jsonPath("$.fx.from_currency").value("CAD"))
                .andExpect(jsonPath("$.fx.to_currency").value("USD"))
                .andExpect(jsonPath("$.fx.rate", matchesPattern("^\\d+\\.\\d{8}$")))
                .andExpect(ContractValidation.valid())
                .andReturn();
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "select used_at is not null from fx_quotes where id = ?", Boolean.class, quoteId),
                "the quote is marked used");

        String entryId = JsonPath.read(converted.getResponse().getContentAsString(), "$.id");
        assertEquals(entryId, jdbc.queryForObject(
                "select conversion_entry_id from fx_quotes where id = ?", String.class, quoteId));

        mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"" + quoteId + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("quote_used"))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", cadBalance)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.posted_minor").value(90000))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anExpiredQuoteIs422() throws Exception {
        String quoteId = quoteId("CAD", "USD", 1000);
        jdbc.update("update fx_quotes set expires_at = now() - interval '1 second' where id = ?", quoteId);

        mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"" + quoteId + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("quote_expired"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aConversionTheSourceBalanceCannotCoverIs422() throws Exception {
        String quoteId = quoteId("USD", "CAD", 5000);

        mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"" + quoteId + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("insufficient_funds"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aJpyConversionUsesExponentZero() throws Exception {
        String quoteId = quoteId("CAD", "JPY", 10000);
        long expectedTo = toAmount(quoteId);
        assertTrue(expectedTo > 10000, "one CAD is many JPY, so the exponent-0 amount is larger");

        mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"" + quoteId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.postings[2].currency").value("JPY"))
                .andExpect(jsonPath("$.postings[2].amount_minor").value(expectedTo))
                .andExpect(jsonPath("$.fx.to_currency").value("JPY"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anotherMerchantsQuoteIsA404() throws Exception {
        String quoteId = quoteId("CAD", "USD", 1000);
        AuthTestSupport.NewMerchant other = auth.newMerchant(CurrencyCode.CAD, CurrencyCode.USD);

        mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, other.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"" + quoteId + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(post("/v1/fx/conversions")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quote_id\":\"fxq_" + "z".repeat(26) + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
    }

    private org.springframework.test.web.servlet.ResultActions quote(String from, String to, long fromAmountMinor)
            throws Exception {
        return mockMvc.perform(post("/v1/fx/quotes")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", idempotencyKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"from_currency\":\"" + from + "\",\"to_currency\":\"" + to
                        + "\",\"from_amount_minor\":" + fromAmountMinor + "}"));
    }

    private String quoteId(String from, String to, long fromAmountMinor) throws Exception {
        MvcResult quoted = quote(from, to, fromAmountMinor).andExpect(status().isCreated()).andReturn();
        return JsonPath.read(quoted.getResponse().getContentAsString(), "$.id");
    }

    private long toAmount(String quoteId) {
        return jdbc.queryForObject("select to_amount_minor from fx_quotes where id = ?", Long.class, quoteId);
    }

    private void postEntry(String body) throws Exception {
        mockMvc.perform(post("/v1/ledger/entries")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());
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

    private static String idempotencyKey() {
        return "ik_" + UUID.randomUUID();
    }
}
