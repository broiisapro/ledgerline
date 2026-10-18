package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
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
 * {@code GET /v1/ledger/trial_balance} (FR-1.8): debits, credits and net per currency and layer,
 * current and as of an instant, with every net zero.
 */
@AutoConfigureMockMvc
class LedgerTrialBalanceIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void setUp() {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant(CurrencyCode.CAD);
    }

    @Test
    void anEmptyLedgerBalancesWithNoRows() throws Exception {
        mockMvc.perform(get("/v1/ledger/trial_balance")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true))
                .andExpect(jsonPath("$.rows.length()").value(0))
                .andExpect(jsonPath("$.as_of").exists())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void everyCurrencyAndLayerNetsToZeroAndAsOfIsInclusive() throws Exception {
        String source = createAccount("source");
        String sink = accountId("platform_equity");
        MvcResult created = mockMvc.perform(post("/v1/ledger/entries")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"OPENING","description":"fund","postings":[
                                  {"account_id":"%s","amount_minor":1250,"currency":"CAD","layer":"POSTED"},
                                  {"account_id":"%s","amount_minor":-1250,"currency":"CAD","layer":"POSTED"}]}
                                """.formatted(source, sink)))
                .andExpect(status().isCreated())
                .andReturn();
        Instant effectiveAt = Instant.parse(JsonPath.read(created.getResponse().getContentAsString(),
                "$.effective_at"));

        mockMvc.perform(get("/v1/ledger/trial_balance")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true))
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.rows[0].currency").value("CAD"))
                .andExpect(jsonPath("$.rows[0].layer").value("POSTED"))
                .andExpect(jsonPath("$.rows[0].debits_minor").value(1250))
                .andExpect(jsonPath("$.rows[0].credits_minor").value(1250))
                .andExpect(jsonPath("$.rows[0].net_minor").value(0))
                .andExpect(ContractValidation.valid());

        MvcResult asOf = mockMvc.perform(get("/v1/ledger/trial_balance").param("as_of", effectiveAt.toString())
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(ContractValidation.valid())
                .andReturn();
        assertEquals(effectiveAt, Instant.parse(JsonPath.read(asOf.getResponse().getContentAsString(), "$.as_of")),
                "the report is stamped with the requested instant");

        mockMvc.perform(get("/v1/ledger/trial_balance").param("as_of", effectiveAt.minusNanos(1000).toString())
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true))
                .andExpect(jsonPath("$.rows.length()").value(0))
                .andExpect(ContractValidation.valid());
    }

    private String createAccount(String name) throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/ledger/accounts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"ASSET\",\"currency\":\"CAD\",\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(created.getResponse().getContentAsString(), "$.id");
    }

    private String accountId(String name) throws Exception {
        MvcResult listed = mockMvc.perform(get("/v1/ledger/accounts").param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> accounts = JsonPath.read(listed.getResponse().getContentAsString(), "$.data");
        return (String) accounts.stream()
                .filter(account -> name.equals(account.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no account named " + name))
                .get("id");
    }

    private static String idempotencyKey() {
        return "ik_" + UUID.randomUUID();
    }
}
