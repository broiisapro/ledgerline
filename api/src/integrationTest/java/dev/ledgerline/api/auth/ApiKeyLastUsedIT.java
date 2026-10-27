package dev.ledgerline.api.auth;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static dev.ledgerline.db.jooq.Tables.API_KEYS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.sim.SimClock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Issue #185 at the database boundary: authentication writes {@code last_used_at} once per key per
 * minute, {@code GET /v1/api_keys} serves exactly the value that was written, and a failing write
 * never fails the request.
 *
 * <p>The gate is exercised through the real HTTP filter chain and through a service built with an
 * advanceable {@link SimClock}, so "a minute later" is exact instead of a sleep.
 */
@AutoConfigureMockMvc
class ApiKeyLastUsedIT extends PostgresIT {

    private static final Instant NOON = Instant.parse("2026-10-17T12:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private ApiKeyUsageRecorder usage;

    @Autowired
    private PlatformTransactionManager transactions;

    @Value("${ledgerline.auth.api-key-pepper}")
    private String pepper;

    @Test
    void twoAuthenticatedRequestsWithinAMinuteWriteOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        assertNull(lastUsed(merchant.merchantId()), "a fresh key has never been used");

        mockMvc.perform(get("/v1/ledger/accounts").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk());
        OffsetDateTime first = lastUsed(merchant.merchantId());
        assertNotNull(first, "the first request records the use");

        mockMvc.perform(get("/v1/ledger/accounts").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk());

        assertEquals(first, lastUsed(merchant.merchantId()),
                "the second request inside the minute must not commit another write");
    }

    @Test
    void theGateHoldsForAMinuteAndTheListShowsTheRecordedValue() throws Exception {
        AuthTestSupport support = AuthTestSupport.from(context);
        AuthTestSupport.NewMerchant merchant = support.newMerchant();
        AuthTestSupport.LoggedIn session = support.login(mockMvc, merchant);
        IssuedApiKey key = context.getBean(ApiKeyService.class).issue(merchant.merchantId(), "gate");
        SimClock clock = SimClock.at(NOON);
        ApiKeyService service = service(clock);

        assertNull(lastUsed(key.id()));

        assertTrue(service.authenticate(key.secret()).isPresent());
        assertEquals(NOON, lastUsed(key.id()).toInstant(), "the first use is recorded at the injected clock");

        clock.advance(Duration.ofSeconds(59));
        assertTrue(service.authenticate(key.secret()).isPresent());
        assertEquals(NOON, lastUsed(key.id()).toInstant(), "a use inside the minute writes nothing");

        OffsetDateTime shown = listedLastUsed(session, key.id());
        assertEquals(NOON, shown.toInstant(), "GET /v1/api_keys serves the value that was written");
        assertTrue(Duration.between(shown.toInstant(), clock.instant()).abs()
                        .compareTo(ApiKeyUsageRecorder.MIN_WRITE_INTERVAL) <= 0,
                "the stored value is no older than a minute plus the request time");

        clock.advance(ApiKeyUsageRecorder.MIN_WRITE_INTERVAL.minusSeconds(59));
        assertTrue(service.authenticate(key.secret()).isPresent());
        assertEquals(clock.instant(), lastUsed(key.id()).toInstant(),
                "a use a minute after the write records again");
    }

    @Test
    void aFailedWriteDoesNotFailAuthentication() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        IssuedApiKey key = context.getBean(ApiKeyService.class).issue(merchant.merchantId(), "failing writer");
        SimClock clock = SimClock.at(NOON);
        AtomicInteger attempts = new AtomicInteger();
        ApiKeyService service = new ApiKeyService(dsl, ids, clock, new ApiKeyUsageRecorder(clock, (keyId, at) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("simulated database failure");
        }), pepper);

        assertTrue(service.authenticate(key.secret()).isPresent(), "the key still authenticates");
        assertEquals(1, attempts.get());
        assertEquals(merchant.merchantId(), service.authenticate(key.secret()).orElseThrow().merchantId());

        clock.advance(Duration.ofSeconds(10));
        assertTrue(service.authenticate(key.secret()).isPresent());
        assertEquals(1, attempts.get(), "a failed write still counts against the minute");
        assertNull(lastUsed(key.id()), "the failed write must not invent a timestamp");
    }

    @Test
    void theUsageWriteCommitsOnItsOwnWhenTheRequestTransactionRollsBack() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        IssuedApiKey key = context.getBean(ApiKeyService.class).issue(merchant.merchantId(), "own transaction");
        assertNull(lastUsed(key.id()));

        // The Spring bean, so the REQUIRES_NEW advice is on the call path. The outer transaction is
        // the request's business transaction standing in for a handler that fails after authenticating.
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> {
                    usage.recordUse(key.id());
                    throw new IllegalStateException("the business transaction fails after authenticating");
                }));

        assertNotNull(lastUsed(key.id()),
                "the bookkeeping write must commit in its own transaction, not with the failed request");
    }

    private ApiKeyService service(SimClock clock) {
        return new ApiKeyService(dsl, ids, clock,
                new ApiKeyUsageRecorder(clock, new PostgresApiKeyLastUsedWriter(dsl)), pepper);
    }

    private OffsetDateTime lastUsed(String keyId) {
        return dsl.select(API_KEYS.LAST_USED_AT)
                .from(API_KEYS)
                .where(API_KEYS.ID.eq(keyId))
                .fetchOne(API_KEYS.LAST_USED_AT);
    }

    private OffsetDateTime lastUsed(MerchantId merchantId) {
        return dsl.select(API_KEYS.LAST_USED_AT)
                .from(API_KEYS)
                .where(API_KEYS.MERCHANT_ID.eq(merchantId.value()))
                .fetchOne(API_KEYS.LAST_USED_AT);
    }

    /** The key's entry in the dashboard's own list response, as the client sees it. */
    private OffsetDateTime listedLastUsed(AuthTestSupport.LoggedIn session, String keyId) throws Exception {
        MvcResult listed = mockMvc.perform(withSession(get("/v1/api_keys"), session))
                .andExpect(status().isOk())
                .andReturn();
        List<String> values = JsonPath.read(listed.getResponse().getContentAsString(),
                "$.data[?(@.id == '" + keyId + "')].last_used_at");
        assertEquals(1, values.size(), "the key must appear exactly once in the list: " + values);
        return OffsetDateTime.parse(values.getFirst());
    }
}
