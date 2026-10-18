package dev.ledgerline.api;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import static dev.ledgerline.api.support.AuthTestSupport.withSession;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * FR-1.22 dashboard API key management: create (secret shown once), list (prefixes only), roll and
 * revoke — session-only, contract-validated, with the key's lifecycle proven end to end.
 */
@AutoConfigureMockMvc
class ApiKeysIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private AuthTestSupport.LoggedIn session;

    @BeforeEach
    void signIn() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant();
        session = auth.login(mockMvc, merchant);
    }

    @Test
    void createReturnsTheSecretOnceAndTheListShowsOnlyThePrefix() throws Exception {
        MvcResult created = mockMvc.perform(withSession(post("/v1/api_keys"), session)
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"CI server\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id", matchesPattern("^key_[0-9a-hjkmnp-tv-z]{26}$")))
                .andExpect(jsonPath("$.name").value("CI server"))
                .andExpect(jsonPath("$.display_prefix", matchesPattern("^sk_test_[0-9A-Za-z]{4}$")))
                .andExpect(jsonPath("$.secret", matchesPattern("^sk_test_[0-9A-Za-z]{32}$")))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.default_api_version").value("2027-02-01"))
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(ContractValidation.valid())
                .andReturn();

        String secret = JsonPath.read(created.getResponse().getContentAsString(), "$.secret");
        String prefix = JsonPath.read(created.getResponse().getContentAsString(), "$.display_prefix");

        mockMvc.perform(withSession(get("/v1/api_keys"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].display_prefix").value(prefix))
                .andExpect(jsonPath("$.data[0].secret").doesNotExist())
                .andExpect(jsonPath("$.next_cursor").value(nullValue()))
                .andExpect(ContractValidation.valid());

        // the plaintext is only ever in the create response, but it does authenticate
        mockMvc.perform(get("/v1/reconciliation/runs").header(HttpHeaders.AUTHORIZATION, "Bearer " + secret))
                .andExpect(status().isNotImplemented());
    }

    @Test
    void rollReplacesTheSecretAndInvalidatesTheOldOne() throws Exception {
        CreatedKey key = createKey("before roll");

        MvcResult rolled = mockMvc.perform(withSession(post("/v1/api_keys/{id}/roll", key.id()), session)
                        .header("Idempotency-Key", idempotencyKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.rolled_at").exists())
                .andExpect(jsonPath("$.secret", matchesPattern("^sk_test_[0-9A-Za-z]{32}$")))
                .andExpect(ContractValidation.valid())
                .andReturn();

        String newSecret = JsonPath.read(rolled.getResponse().getContentAsString(), "$.secret");
        assertNotEquals(key.secret(), newSecret, "roll must mint a new secret");

        mockMvc.perform(get("/v1/reconciliation/runs").header(HttpHeaders.AUTHORIZATION, "Bearer " + key.secret()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v1/reconciliation/runs").header(HttpHeaders.AUTHORIZATION, "Bearer " + newSecret))
                .andExpect(status().isNotImplemented());
    }

    @Test
    void revokeMakesTheKeyStopWorking() throws Exception {
        CreatedKey key = createKey("to revoke");

        mockMvc.perform(withSession(post("/v1/api_keys/{id}/revoke", key.id()), session)
                        .header("Idempotency-Key", idempotencyKey()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("revoked"))
                .andExpect(jsonPath("$.revoked_at").exists())
                .andExpect(jsonPath("$.secret").doesNotExist())
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/reconciliation/runs").header(HttpHeaders.AUTHORIZATION, "Bearer " + key.secret()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rollingARevokedKeyIs409() throws Exception {
        CreatedKey key = createKey("roll a revoked key");

        mockMvc.perform(withSession(post("/v1/api_keys/{id}/revoke", key.id()), session)
                        .header("Idempotency-Key", idempotencyKey()))
                .andExpect(status().isOk());

        mockMvc.perform(withSession(post("/v1/api_keys/{id}/roll", key.id()), session)
                        .header("Idempotency-Key", idempotencyKey()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"));
    }

    @Test
    void anotherMerchantsKeyIdIs404() throws Exception {
        AuthTestSupport.NewMerchant other = auth.newMerchant();
        AuthTestSupport.LoggedIn otherSession = auth.login(mockMvc, other);
        CreatedKey key = createKey("belongs to the first merchant");

        mockMvc.perform(withSession(post("/v1/api_keys/{id}/roll", key.id()), otherSession)
                        .header("Idempotency-Key", idempotencyKey()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));
    }

    @Test
    void theListPaginatesWithCursors() throws Exception {
        createKey("page one");
        createKey("page two");
        createKey("page three");

        // the merchant's signup key plus the three above: two pages of two
        MvcResult first = mockMvc.perform(withSession(get("/v1/api_keys"), session).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.next_cursor").value(not(nullValue())))
                .andExpect(ContractValidation.valid())
                .andReturn();

        String cursor = JsonPath.read(first.getResponse().getContentAsString(), "$.next_cursor");

        mockMvc.perform(withSession(get("/v1/api_keys"), session).param("limit", "2").param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.next_cursor").value(nullValue()));
    }

    @Test
    void aBearerKeyCannotManageKeys() throws Exception {
        mockMvc.perform(get("/v1/api_keys").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    private CreatedKey createKey(String name) throws Exception {
        MvcResult created = mockMvc.perform(withSession(post("/v1/api_keys"), session)
                        .header("Idempotency-Key", idempotencyKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String body = created.getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");
        String secret = JsonPath.read(body, "$.secret");
        assertNotNull(id);
        assertNotNull(secret);
        return new CreatedKey(id, secret);
    }

    private static String idempotencyKey() {
        return "ik_test_" + UUID.randomUUID();
    }

    private record CreatedKey(String id, String secret) {
    }
}
