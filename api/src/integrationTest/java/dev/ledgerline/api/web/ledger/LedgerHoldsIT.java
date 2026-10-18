package dev.ledgerline.api.web.ledger;

import static org.hamcrest.Matchers.matchesPattern;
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
 * Holds over HTTP (FR-1.5, FR-1.6): placing one encumbers the account's available balance, release
 * restores it, capture moves the captured amount out in one entry that also releases the
 * encumbrance, and every state and amount rule has its contract-validated answer.
 */
@AutoConfigureMockMvc
class LedgerHoldsIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private String reserve;
    private String equity;

    @BeforeEach
    void setUp() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant(CurrencyCode.CAD);
        reserve = createAccount("reserve", "ASSET", "CAD");
        equity = accountId("platform_equity");
        postEntry("""
                {"type":"OPENING","description":"fund reserve","postings":[
                  {"account_id":"%s","amount_minor":1000,"currency":"CAD","layer":"POSTED"},
                  {"account_id":"%s","amount_minor":-1000,"currency":"CAD","layer":"POSTED"}]}
                """.formatted(reserve, equity));
    }

    @Test
    void placingAHoldEncumbersAvailableAndReleasingRestoresIt() throws Exception {
        MvcResult placed = placeHold(reserve, 400, null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id", matchesPattern("^hl_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.account_id").value(reserve))
                .andExpect(jsonPath("$.amount_minor").value(400))
                .andExpect(jsonPath("$.currency").value("CAD"))
                .andExpect(jsonPath("$.state").value("active"))
                .andExpect(jsonPath("$.entry_id", matchesPattern("^je_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.release_entry_id").doesNotExist())
                .andExpect(jsonPath("$.expires_at").doesNotExist())
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(ContractValidation.valid())
                .andReturn();
        String holdId = JsonPath.read(placed.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", reserve)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.posted_minor").value(1000))
                .andExpect(jsonPath("$.available_minor").value(600))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/holds/{id}", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("active"))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(post("/v1/ledger/holds/{id}/release", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"authorization expired\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("released"))
                .andExpect(jsonPath("$.release_entry_id", matchesPattern("^je_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.released_at").exists())
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", reserve)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available_minor").value(1000))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(post("/v1/ledger/holds/{id}/release", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aHoldThatWouldOverdrawIs422() throws Exception {
        placeHold(reserve, 1001, null)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("insufficient_funds"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void captureReleasesTheEncumbranceAndMovesTheCapturedAmount() throws Exception {
        String holdId = JsonPath.read(placeHold(reserve, 400, null)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");

        mockMvc.perform(post("/v1/ledger/holds/{id}/capture", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":250}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hold.state").value("captured"))
                .andExpect(jsonPath("$.hold.captured_minor").value(250))
                .andExpect(jsonPath("$.hold.capture_entry_id", matchesPattern("^je_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.hold.captured_at").exists())
                .andExpect(jsonPath("$.entry.type").value("TRANSFER"))
                .andExpect(jsonPath("$.entry.postings.length()").value(4))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/accounts/{id}/balances", reserve)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.posted_minor").value(750))
                .andExpect(jsonPath("$.available_minor").value(750))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(post("/v1/ledger/holds/{id}/capture", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void capturingMoreThanHeldIs422AndTheHoldStaysActive() throws Exception {
        String holdId = JsonPath.read(placeHold(reserve, 400, null)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");

        mockMvc.perform(post("/v1/ledger/holds/{id}/capture", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":401}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/ledger/holds/{id}", holdId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("active"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void listFiltersAndPagesAndAnotherMerchantsHoldIsA404() throws Exception {
        String first = JsonPath.read(placeHold(reserve, 100, null)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");
        String second = JsonPath.read(placeHold(reserve, 200, null)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");

        MvcResult listed = mockMvc.perform(get("/v1/ledger/holds").param("account_id", reserve)
                        .param("state", "active").param("limit", "1")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(second))
                .andExpect(jsonPath("$.next_cursor").isNotEmpty())
                .andExpect(ContractValidation.valid())
                .andReturn();
        String cursor = JsonPath.read(listed.getResponse().getContentAsString(), "$.next_cursor");

        mockMvc.perform(get("/v1/ledger/holds").param("cursor", cursor)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(first))
                .andExpect(jsonPath("$.next_cursor").value(nullValue()))
                .andExpect(ContractValidation.valid());

        AuthTestSupport.NewMerchant other = auth.newMerchant(CurrencyCode.CAD);
        mockMvc.perform(get("/v1/ledger/holds/{id}", first)
                        .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());
        mockMvc.perform(get("/v1/ledger/holds/{id}", "hl_" + "z".repeat(26))
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anExpiryInTheFutureIsReported() throws Exception {
        placeHold(reserve, 100, "2027-01-01T00:00:00Z")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.expires_at").value("2027-01-01T00:00:00Z"))
                .andExpect(ContractValidation.valid());
    }

    private org.springframework.test.web.servlet.ResultActions placeHold(String accountId, long amountMinor,
            String expiresAt) throws Exception {
        String body = expiresAt == null
                ? "{\"account_id\":\"" + accountId + "\",\"amount_minor\":" + amountMinor
                        + ",\"currency\":\"CAD\"}"
                : "{\"account_id\":\"" + accountId + "\",\"amount_minor\":" + amountMinor
                        + ",\"currency\":\"CAD\",\"expires_at\":\"" + expiresAt + "\"}";
        return mockMvc.perform(post("/v1/ledger/holds")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", idempotencyKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private void postEntry(String body) throws Exception {
        mockMvc.perform(post("/v1/ledger/entries")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());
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
