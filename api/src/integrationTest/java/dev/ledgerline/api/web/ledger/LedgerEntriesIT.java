package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
 * The journal entries HTTP surface (FR-1.2, FR-1.3, FR-1.6): posting, every rejection mapping,
 * listing with filters and pagination, lookup, reversal, and tenant scoping. Every exchange is
 * validated against the committed contract.
 */
@AutoConfigureMockMvc
class LedgerEntriesIT extends PostgresIT {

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
        source = createAccount("source", "ASSET", "CAD");
        sink = createAccount("sink", "ASSET", "CAD");
        equity = accountId("platform_equity");
    }

    @Test
    void postReturnsTheStoredEntryAndEveryFieldIsOnTheWire() throws Exception {
        MvcResult created = postEntry("""
                {"type":"OPENING","description":"fund","metadata":{"trace":"t1"},"postings":[
                  {"account_id":"%s","amount_minor":1000,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-1000,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(source, equity))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", nullValue()))
                .andExpect(jsonPath("$.id", matchesPattern("^je_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.merchant_id").value(merchant.merchantId().value()))
                .andExpect(jsonPath("$.type").value("OPENING"))
                .andExpect(jsonPath("$.description").value("fund"))
                .andExpect(jsonPath("$.effective_at").exists())
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(jsonPath("$.reverses_entry_id").doesNotExist())
                .andExpect(jsonPath("$.reversed_by_entry_id").doesNotExist())
                .andExpect(jsonPath("$.postings.length()").value(2))
                .andExpect(jsonPath("$.postings[0].account_id").value(source))
                .andExpect(jsonPath("$.postings[0].amount_minor").value(1000))
                .andExpect(jsonPath("$.postings[0].currency").value("CAD"))
                .andExpect(jsonPath("$.postings[0].layer").value("POSTED"))
                .andExpect(jsonPath("$.metadata.trace").value("t1"))
                .andExpect(ContractValidation.valid())
                .andReturn();

        String entryId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        mockMvc.perform(get("/v1/ledger/entries/{id}", entryId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(entryId))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void rejectionsMapToTheContractsCodes() throws Exception {
        postEntry("""
                {"type":"TRANSFER","postings":[
                  {"account_id":"%s","amount_minor":10,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-9,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(source, sink))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("unbalanced_entry"))
                .andExpect(ContractValidation.valid());

        postEntry("""
                {"type":"TRANSFER","postings":[
                  {"account_id":"%s","amount_minor":10,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":0,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-10,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(source, sink, source))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("zero_amount"))
                .andExpect(ContractValidation.valid());

        postEntry("""
                {"type":"TRANSFER","postings":[
                  {"account_id":"%s","amount_minor":10,"currency":"USD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-10,"currency":"USD","layer":"POSTED"}]}
                """.formatted(source, sink))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("currency_mismatch"))
                .andExpect(ContractValidation.valid());

        postEntry("""
                {"type":"TRANSFER","postings":[
                  {"account_id":"%s","amount_minor":-100,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":100,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(source, sink))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("insufficient_funds"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anotherMerchantsAccountIsANotFoundNeverAForbidden() throws Exception {
        AuthTestSupport.NewMerchant other = auth.newMerchant(CurrencyCode.CAD);
        MvcResult theirAccount = mockMvc.perform(get("/v1/ledger/accounts").param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> accounts = JsonPath.read(theirAccount.getResponse().getContentAsString(), "$.data");
        String foreign = (String) accounts.getFirst().get("id");

        postEntry("""
                {"type":"TRANSFER","postings":[
                  {"account_id":"%s","amount_minor":10,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-10,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(foreign, source))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void listFiltersAndPaginatesNewestFirst() throws Exception {
        String first = entryId(postEntry(opening("first")).andExpect(status().isCreated()).andReturn());
        String second = entryId(postEntry(opening("second")).andExpect(status().isCreated()).andReturn());
        String third = entryId(postEntry(opening("third")).andExpect(status().isCreated()).andReturn());

        MvcResult page = mockMvc.perform(get("/v1/ledger/entries").param("limit", "2")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(third))
                .andExpect(jsonPath("$.data[1].id").value(second))
                .andExpect(jsonPath("$.next_cursor").isNotEmpty())
                .andExpect(ContractValidation.valid())
                .andReturn();
        String cursor = JsonPath.read(page.getResponse().getContentAsString(), "$.next_cursor");

        mockMvc.perform(get("/v1/ledger/entries").param("limit", "2").param("cursor", cursor)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(first))
                .andExpect(jsonPath("$.next_cursor").value(nullValue()))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/entries").param("account_id", source).param("type", "OPENING")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(ContractValidation.valid());

        MvcResult filtered = mockMvc.perform(get("/v1/ledger/entries").param("from", "2099-01-01T00:00:00Z")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0))
                .andExpect(ContractValidation.valid())
                .andReturn();
        assertTrue(filtered.getResponse().getContentAsString().contains("\"next_cursor\":null"));
    }

    @Test
    void reverseCreatesALinkedReversalAndASecondReverseIsAConflict() throws Exception {
        String entryId = entryId(postEntry(opening("fund")).andExpect(status().isCreated()).andReturn());

        MvcResult reversed = mockMvc.perform(post("/v1/ledger/entries/{id}/reverse", entryId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"posted twice\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("REVERSAL"))
                .andExpect(jsonPath("$.reverses_entry_id").value(entryId))
                .andExpect(jsonPath("$.postings[0].amount_minor").value(-1000))
                .andExpect(jsonPath("$.postings[1].amount_minor").value(1000))
                .andExpect(ContractValidation.valid())
                .andReturn();
        String reversalId = JsonPath.read(reversed.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/ledger/entries/{id}", entryId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reversed_by_entry_id").value(reversalId))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(post("/v1/ledger/entries/{id}/reverse", entryId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"again\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("already_reversed"))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(post("/v1/ledger/entries/{id}/reverse", "je_" + "z".repeat(26))
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"ghost\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());
    }

    private String opening(String description) {
        return """
                {"type":"OPENING","description":"%s","postings":[
                  {"account_id":"%s","amount_minor":1000,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-1000,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(description, source, equity);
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

    private org.springframework.test.web.servlet.ResultActions postEntry(String body) throws Exception {
        return mockMvc.perform(post("/v1/ledger/entries")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", idempotencyKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String entryId(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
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

    private static String idempotencyKey() {
        return "ik_" + UUID.randomUUID();
    }
}
