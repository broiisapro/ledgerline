package dev.ledgerline.api.auth;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.LedgerlineApplication;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The request limit of an API key over HTTP, and with two applications on one database. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {"ledgerline.ratelimit.per-second=100", "ledgerline.ratelimit.burst=200"})
class ApiKeyRateLimitIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ApiKeyRateLimiter limiter;

    @Autowired
    private RateLimitBuckets buckets;

    @Autowired
    private Clock clock;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private String keyId;

    @BeforeEach
    void newKey() {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant();
        keyId = jdbc.queryForObject("select id from api_keys where merchant_id = ?", String.class,
                merchant.merchantId().value());
    }

    @Test
    void everyAnswerToAKeySaysHowMuchIsLeft() throws Exception {
        mockMvc.perform(bearer(get("/v1/payment_intents")))
                .andExpect(status().isOk())
                .andExpect(header().string("RateLimit-Limit", "200"))
                .andExpect(header().string("RateLimit-Remaining", "199"))
                .andExpect(header().string("RateLimit-Reset", "1"))
                .andExpect(ContractValidation.valid());

        for (MockHttpServletRequestBuilder request : List.of(
                get("/v1/payment_intents/pi_missing"),
                get("/v1/payment_intents").header("Ledgerline-Version", "1999-01-01"),
                get("/v1/api_keys"),
                newPayment("ik_headers"),
                newPayment("ik_headers"))) {
            mockMvc.perform(bearer(request))
                    .andExpect(header().string("RateLimit-Limit", "200"))
                    .andExpect(header().exists("RateLimit-Remaining"))
                    .andExpect(header().exists("RateLimit-Reset"));
        }
    }

    @Test
    void aRequestOverTheLimitIsRefusedAndChangesNothing() throws Exception {
        leaveTokens(1);

        mockMvc.perform(bearer(newPayment("ik_allowed"))).andExpect(status().isCreated())
                .andExpect(header().string("RateLimit-Remaining", "0"));
        mockMvc.perform(bearer(newPayment("ik_refused")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(header().string("RateLimit-Limit", "200"))
                .andExpect(header().string("RateLimit-Remaining", "0"))
                .andExpect(header().string("RateLimit-Reset", "2"))
                .andExpect(jsonPath("$.code").value("rate_limited"))
                .andExpect(jsonPath("$.detail").value("This API key may send 100 requests per second; retry in 1 s."))
                .andExpect(jsonPath("$.request_id").isNotEmpty())
                .andExpect(ContractValidation.valid());

        assertAll(
                () -> assertEquals(1, count("select count(*) from payment_intents where merchant_id = ?")),
                () -> assertEquals(1, count("select count(*) from idempotency_keys where merchant_id = ?"),
                        "the refused request must stay free to be sent again"));
    }

    @Test
    void aSessionHasNoLimitAndAnUnknownKeyNoHeaders() throws Exception {
        leaveTokens(0);
        mockMvc.perform(bearer(get("/v1/payment_intents"))).andExpect(status().isTooManyRequests());

        mockMvc.perform(withSession(get("/v1/payment_intents"), auth.login(mockMvc, merchant)))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("RateLimit-Limit"));
        mockMvc.perform(get("/v1/payment_intents").header(HttpHeaders.AUTHORIZATION, "Bearer sk_test_unknown"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("RateLimit-Limit"));
    }

    @Test
    void aKeysOwnLimitReplacesTheDefault() throws Exception {
        jdbc.update("update api_keys set rate_limit_per_second = 10000 where id = ?", keyId);

        mockMvc.perform(bearer(get("/v1/payment_intents")))
                .andExpect(header().string("RateLimit-Limit", "20000"));
    }

    @Test
    void aThousandRequestsWriteTheBucketAtMostOncePerTwenty() {
        AtomicInteger writes = new AtomicInteger();
        RateLimitBuckets counted = (key, instance, releasedAt, limit, now, leaseTime) -> {
            writes.incrementAndGet();
            return buckets.take(key, instance, releasedAt, limit, now, leaseTime);
        };
        ApiKeyRateLimiter counting = new ApiKeyRateLimiter(counted, clock, new RateLimit(100, 200));

        for (int i = 0; i < 1_000; i++) {
            assertTrue(counting.check(keyId, 10_000).allowed(), "request " + i);
        }
        assertTrue(writes.get() <= 50, "bucket writes for 1,000 requests: " + writes);
    }

    @Test
    void twoApplicationsNeverExceedTheLimitTogether() throws Exception {
        try (ConfigurableApplicationContext second = secondApplication()) {
            ApiKeyRateLimiter other = second.getBean(ApiKeyRateLimiter.class);
            long start = System.nanoTime();
            int allowed = 0;
            try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Integer>> results = new ArrayList<>();
                for (ApiKeyRateLimiter instance : Stream.of(limiter, other, limiter, other, limiter, other).toList()) {
                    results.add(threads.submit(() -> {
                        int mine = 0;
                        while (System.nanoTime() - start < 3_000_000_000L) {
                            mine += instance.check(keyId, null).allowed() ? 1 : 0;
                            Thread.sleep(1);
                        }
                        return mine;
                    }));
                }
                for (Future<Integer> result : results) {
                    allowed += result.get();
                }
            }
            double seconds = (System.nanoTime() - start) / 1e9;

            assertTrue(allowed <= 200 + 100 * seconds, allowed + " requests in " + seconds + " s");
            assertTrue(allowed >= 400, "both together must also get what they may: " + allowed);
            assertEquals(2, jdbc.queryForObject("select count(*) from api_key_rate_buckets, "
                    + "jsonb_object_keys(leases) where key_id = ?", Integer.class, keyId), "both must have taken part");
        }
    }

    /** Leaves this many tokens and stops the refill, by a time a little ahead of the clock. */
    private void leaveTokens(int tokens) {
        jdbc.update("insert into api_key_rate_buckets (key_id, tokens_micro, refilled_at) "
                + "values (?, ?, now() + interval '30 seconds')", keyId, tokens * RateLimit.MICROS_PER_TOKEN);
    }

    private int count(String sql) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Integer.class, merchant.merchantId().value()));
    }

    private MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, merchant.authorization());
    }

    private MockHttpServletRequestBuilder newPayment(String idempotencyKey) {
        return post("/v1/payment_intents")
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount_minor\":100,\"currency\":\"CAD\"}");
    }

    private ConfigurableApplicationContext secondApplication() {
        List<String> arguments = new ArrayList<>(List.of("--server.port=0",
                "--spring.datasource.hikari.maximum-pool-size=2"));
        for (String setting : List.of("spring.datasource.url", "spring.datasource.username",
                "spring.datasource.password", "spring.flyway.url", "spring.flyway.user", "spring.flyway.password",
                "ledgerline.ratelimit.per-second", "ledgerline.ratelimit.burst",
                "ledgerline.outbox.relay.enabled", "ledgerline.webhooks.dispatcher.enabled",
                "ledgerline.payments.recovery.enabled", "ledgerline.recon.scheduler.enabled",
                "ledgerline.payouts.scheduler.enabled")) {
            arguments.add("--" + setting + "=" + environment.getRequiredProperty(setting));
        }
        return new SpringApplicationBuilder(LedgerlineApplication.class).run(arguments.toArray(String[]::new));
    }
}
