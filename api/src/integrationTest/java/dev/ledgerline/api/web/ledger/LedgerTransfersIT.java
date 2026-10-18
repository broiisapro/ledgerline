package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * {@code POST /v1/ledger/transfers} (FR-1.2): the two-posting transfer, its rejection mappings,
 * and the idempotent replay that decision K12 promises for every mutating POST under {@code /v1}.
 */
@AutoConfigureMockMvc
class LedgerTransfersIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private String source;
    private String sink;
    private String equity;

    @BeforeEach
    void setUp() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant(CurrencyCode.CAD);
        source = createAccount("source");
        sink = createAccount("sink");
        equity = accountId("platform_equity");
        postEntry("/v1/ledger/entries", """
                {"type":"OPENING","description":"fund sink","postings":[
                  {"account_id":"%s","amount_minor":1000,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-1000,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(sink, equity));
    }

    @Test
    void transferDebitsTheFromAccountAndCreditsTheToAccount() throws Exception {
        MvcResult created = transfer(source, sink, 250, "CAD")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", nullValue()))
                .andExpect(jsonPath("$.type").value("TRANSFER"))
                .andExpect(jsonPath("$.postings.length()").value(2))
                .andExpect(jsonPath("$.postings[0].account_id").value(source))
                .andExpect(jsonPath("$.postings[0].amount_minor").value(250))
                .andExpect(jsonPath("$.postings[1].account_id").value(sink))
                .andExpect(jsonPath("$.postings[1].amount_minor").value(-250))
                .andExpect(ContractValidation.valid())
                .andReturn();

        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", sink)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.posted_minor").value(750))
                .andExpect(jsonPath("$.available_minor").value(750))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void overdraftAndCurrencyMismatchMapTo422() throws Exception {
        transfer(sink, source, 1001, "CAD")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("insufficient_funds"))
                .andExpect(ContractValidation.valid());

        transfer(source, sink, 100, "USD")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("currency_mismatch"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void theSameIdempotencyKeyReplaysTheStoredResponseAndPostsOnce() throws Exception {
        String key = idempotencyKey();
        MvcResult first = transferWithKey(key, source, sink, 250, "CAD")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", nullValue()))
                .andReturn();

        MvcResult replay = transferWithKey(key, source, sink, 250, "CAD")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn();

        assertEquals(first.getResponse().getContentAsString(), replay.getResponse().getContentAsString(),
                "the replayed body is byte-identical");

        MvcResult listed = mockMvc.perform(get("/v1/ledger/entries").param("type", "TRANSFER")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> entries = JsonPath.read(listed.getResponse().getContentAsString(), "$.data");
        assertEquals(1, entries.size(), "exactly one effect for the key");
    }

    private org.springframework.test.web.servlet.ResultActions transfer(String from, String to, long amountMinor,
            String currency) throws Exception {
        return transferWithKey(idempotencyKey(), from, to, amountMinor, currency);
    }

    private org.springframework.test.web.servlet.ResultActions transferWithKey(String key, String from, String to,
            long amountMinor, String currency) throws Exception {
        return mockMvc.perform(post("/v1/ledger/transfers")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"from_account":"%s","to_account":"%s","amount_minor":%d,"currency":"%s",
                         "description":"test transfer"}
                        """.formatted(from, to, amountMinor, currency)));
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

    private String postEntry(String path, String body) throws Exception {
        MvcResult created = mockMvc.perform(post(path)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(created.getResponse().getContentAsString(), "$.id");
    }

    private static String idempotencyKey() {
        return "ik_" + UUID.randomUUID();
    }
}
