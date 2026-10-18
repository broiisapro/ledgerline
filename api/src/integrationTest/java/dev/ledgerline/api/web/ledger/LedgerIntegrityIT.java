package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.matchesPattern;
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
 * {@code GET /v1/ledger/integrity} (FR-1.17): the projection equals the sums recomputed from the
 * raw postings and every entry balances. The broken case is produced by corrupting a projection row
 * through the application role's UPDATE grant on {@code account_balances}, which is exactly the
 * drift the endpoint exists to catch.
 */
@AutoConfigureMockMvc
class LedgerIntegrityIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private String source;

    @BeforeEach
    void setUp() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant(CurrencyCode.CAD);
        source = createAccount("source");
        String sink = createAccount("sink");
        String equity = accountId("platform_equity");
        mockMvc.perform(post("/v1/ledger/entries")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"OPENING","description":"fund","postings":[
                                  {"account_id":"%s","amount_minor":1000,"currency":"CAD","layer":"POSTED"},
                                  {"account_id":"%s","amount_minor":-1000,"currency":"CAD","layer":"POSTED"}]}
                                """.formatted(source, equity)))
                .andExpect(status().isCreated());
    }

    @Test
    void aHealthyLedgerReportsOkWithTheCounts() throws Exception {
        mockMvc.perform(get("/v1/ledger/integrity")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.checked_at").exists())
                .andExpect(jsonPath("$.accounts_checked").value(10))
                .andExpect(jsonPath("$.entries_checked").value(1))
                .andExpect(jsonPath("$.mismatches.length()").value(0))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aCorruptedProjectionIsReportedAsAMismatch() throws Exception {
        jdbc.update("update account_balances set posted = posted + 1 where account_id = ?", source);

        mockMvc.perform(get("/v1/ledger/integrity")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.mismatches.length()").value(1))
                .andExpect(jsonPath("$.mismatches[0].account_id").value(source))
                .andExpect(jsonPath("$.mismatches[0].kind").value("projection_mismatch"))
                .andExpect(jsonPath("$.mismatches[0].detail", matchesPattern(".*posted_minor.*")))
                .andExpect(ContractValidation.valid());

        jdbc.update("update account_balances set posted = posted - 1 where account_id = ?", source);

        mockMvc.perform(get("/v1/ledger/integrity")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.mismatches.length()").value(0));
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
