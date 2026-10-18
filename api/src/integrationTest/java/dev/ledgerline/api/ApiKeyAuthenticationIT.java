package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.testkit.ProbeController;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * FR-1.22: {@code Authorization: Bearer sk_test_…} authenticates {@code /v1}; keys are stored only
 * as a peppered HMAC plus the display prefix; the version resolves as header, then key pin, then
 * LATEST (decision K9); and another merchant's object is a {@code 404}, never a {@code 403}.
 *
 * <p>The probe endpoints under {@code /v1/test/**} belong to this test's context only and expose
 * what {@link CurrentMerchant} resolved, which is otherwise only observable through endpoints that
 * later issues add.
 */
@AutoConfigureMockMvc
class ApiKeyAuthenticationIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void aMissingOrMalformedAuthorizationHeaderIs401() throws Exception {
        mockMvc.perform(get("/v1/test/probe"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    void aValidKeyReachesTheApplicationAndResolvesTheLatestVersion() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchant_id").value(merchant.merchantId().value()))
                .andExpect(jsonPath("$.api_version").value("2027-02-01"));
    }

    @Test
    void aRevokedKeyIs401() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        jdbc.update("update api_keys set revoked_at = now() where merchant_id = ?", merchant.merchantId().value());

        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    void onlyThePepperedHashAndTheDisplayPrefixAreStored() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String secret = merchant.authorization().substring("Bearer ".length());

        Map<String, Object> stored = jdbc.queryForMap(
                "select key_hash, display_prefix from api_keys where merchant_id = ?", merchant.merchantId().value());

        byte[] hash = (byte[]) stored.get("key_hash");
        assertEquals(32, hash.length, "HMAC-SHA256 is 32 bytes");
        assertEquals(secret.substring(0, 12), stored.get("display_prefix"));
        assertEquals(12, ((String) stored.get("display_prefix")).length());
        assertFalse(new String(hash, StandardCharsets.UTF_8).contains(secret),
                "the plaintext secret must never be stored");
        assertEquals(0, jdbc.queryForObject("select count(*) from api_keys where key_hash = ?::bytea",
                Integer.class, secret.getBytes(StandardCharsets.UTF_8)),
                "no row may be addressed by the plaintext secret");
    }

    @Test
    void lastUsedAtIsRecordedOnUse() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        assertNull(lastUsedAt(merchant.merchantId()), "a fresh key has never been used");

        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk());

        assertNotNull(lastUsedAt(merchant.merchantId()), "authentication records the use");
    }

    @Test
    void anUnknownVersionHeaderIs400() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/test/probe")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "1999-01-01"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unknown_api_version"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("1999-01-01")));
    }

    @Test
    void versionResolutionIsHeaderThenKeyPinThenLatest() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(jsonPath("$.api_version").value("2027-02-01"));

        mockMvc.perform(get("/v1/test/probe")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(jsonPath("$.api_version").value("2026-11-01"));

        jdbc.update("update api_keys set api_version = '2026-11-01' where merchant_id = ?",
                merchant.merchantId().value());
        mockMvc.perform(get("/v1/test/probe").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(jsonPath("$.api_version").value("2026-11-01"));

        mockMvc.perform(get("/v1/test/probe")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2027-02-01"))
                .andExpect(jsonPath("$.api_version").value("2027-02-01"));
    }

    @Test
    void anotherMerchantsObjectIs404Never403() throws Exception {
        AuthTestSupport support = AuthTestSupport.from(context);
        AuthTestSupport.NewMerchant first = support.newMerchant();
        AuthTestSupport.NewMerchant second = support.newMerchant();

        mockMvc.perform(get("/v1/test/scope/" + first.merchantId().value())
                        .header(HttpHeaders.AUTHORIZATION, first.authorization()))
                .andExpect(status().isOk());

        mockMvc.perform(get("/v1/test/scope/" + second.merchantId().value())
                        .header(HttpHeaders.AUTHORIZATION, first.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.status").value(404));
    }

    private Object lastUsedAt(MerchantId merchantId) {
        return jdbc.queryForObject("select last_used_at from api_keys where merchant_id = ?",
                Object.class, merchantId.value());
    }

    @TestConfiguration
    static class ProbeEndpoints {

        @Bean
        ProbeController probeController(CurrentMerchant currentMerchant) {
            return new ProbeController(currentMerchant);
        }
    }
}
