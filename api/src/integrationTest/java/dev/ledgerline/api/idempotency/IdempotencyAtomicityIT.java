package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * Idempotency is atomic: the stored response commits in the same transaction as the business
 * effect, so a failure after the effect leaves neither. It drives the real
 * {@code POST /v1/ledger/transfers} endpoint and injects its faults by spying the merchant-scoped
 * {@link LedgerService}: a failure after the
 * real {@code post}, or a {@link ConcurrencyConflictException} that the filter must retry through
 * the ledger's shared policy — the one mechanism that turns a controller exception into a retried
 * request, because MVC resolves it before the filter sees it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Every background worker is off: these properties replace the list in PostgresIT, and Mockito
        // fails if a worker calls the spied ledger while a test is stubbing it.
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "ledgerline.payments.recovery.enabled=false",
        "ledgerline.recon.scheduler.enabled=false",
        "ledgerline.payouts.scheduler.enabled=false",
        "ledgerline.rail.worker.enabled=false",
        "ledgerline.processor.events.enabled=false",
        "ledgerline.ledger.holds.expiry.enabled=false"
})
class IdempotencyAtomicityIT extends PostgresIT {

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private IdempotencyStore store;

    @Autowired
    private MeterRegistry metrics;

    @MockitoSpyBean
    private MerchantLedgers ledgers;

    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicInteger conflictsToInject = new AtomicInteger();
    private volatile boolean failAfterEffect;

    @BeforeEach
    void injectFaults() {
        conflictsToInject.set(0);
        failAfterEffect = false;
        doAnswer(invocation -> {
            LedgerService real = (LedgerService) invocation.callRealMethod();
            LedgerService faulting = spy(real);
            doAnswer(post -> {
                if (failAfterEffect) {
                    post.callRealMethod();
                    throw new IllegalStateException("injected failure after the effect");
                }
                if (conflictsToInject.getAndUpdate(value -> value > 0 ? value - 1 : 0) > 0) {
                    throw new ConcurrencyConflictException("injected conflict");
                }
                return post.callRealMethod();
            }).when(faulting).post(any(EntryRequest.class));
            return faulting;
        }).when(ledgers).forMerchant(any(MerchantId.class));
    }

    @Test
    void crashAfterEffectBeforeResponseIsImpossible() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        Transfer transfer = transfer(merchant, "atomicity");
        String key = "atomicity-" + UUID.randomUUID();
        failAfterEffect = true;

        HttpResponse<String> failed = post(merchant, key, transfer.body());
        assertEquals(500, failed.statusCode(), failed.body());

        assertEquals(0, transferEntries(merchant), "the rolled-back effect must not survive");
        Record row = idempotencyRow(merchant, key);
        assertEquals("in_progress", row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.RESPONSE_BODY),
                "no response may be stored for a rolled-back effect");
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.LOCKED_UNTIL),
                "the failed key must be released for an immediate retry");

        failAfterEffect = false;
        HttpResponse<String> succeeded = post(merchant, key, transfer.body());
        assertEquals(201, succeeded.statusCode(), "the same key is reusable after the release");
        assertEquals(1, transferEntries(merchant));

        HttpResponse<String> replayed = post(merchant, key, transfer.body());
        assertEquals(201, replayed.statusCode());
        assertEquals("true", replayed.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null));
        assertEquals(succeeded.body(), replayed.body());
        assertEquals(1, transferEntries(merchant), "the replay must not add an effect");
    }

    @Test
    void aConflictRetriesTheWholeRequestThroughTheSharedRetryPolicy() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        Transfer transfer = transfer(merchant, "retry");
        String key = "retry-" + UUID.randomUUID();
        conflictsToInject.set(1);

        HttpResponse<String> result = post(merchant, key, transfer.body());

        assertEquals(201, result.statusCode(), "the second attempt succeeds: " + result.body());
        assertEquals(1, transferEntries(merchant), "the conflicted attempt's effect was rolled back");
        assertEquals("completed", idempotencyRow(merchant, key)
                .get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));
        assertTrue(metrics.get("ledgerline.concurrency.retries").counter().count() >= 1.0,
                "the shared policy records that it retried");
    }

    @Test
    void anExhaustedRetryBudgetAnswers503AndReleasesTheKey() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        Transfer transfer = transfer(merchant, "exhausted");
        String key = "exhausted-" + UUID.randomUUID();
        conflictsToInject.set(100);

        HttpResponse<String> result = post(merchant, key, transfer.body());

        assertEquals(503, result.statusCode(), result.body());
        assertEquals("1", result.headers().firstValue("Retry-After").orElse(null));
        assertTrue(result.body().contains("concurrency_conflict"), result.body());
        assertEquals(0, transferEntries(merchant), "no conflicted attempt may leave an effect behind");
        Record row = idempotencyRow(merchant, key);
        assertEquals("in_progress", row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.RESPONSE_BODY), "a 503 is never stored");
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.LOCKED_UNTIL), "the key is released");

        conflictsToInject.set(0);
        assertEquals(201, post(merchant, key, transfer.body()).statusCode());
        assertEquals(1, transferEntries(merchant));
    }

    @Test
    void completeOutsideATransactionThrows() {
        assertThrows(IllegalTransactionStateException.class, () -> store.complete(
                new MerchantId("mch_00000000000000000000000000"), "no-such-key",
                new StoredResponse(200, Map.of(), new byte[0])));
    }

    /** Two accounts of the merchant and the transfer body that moves 1234 minor units between them. */
    private Transfer transfer(AuthTestSupport.NewMerchant merchant, String tag) {
        LedgerService ledger = ledgers.forMerchant(merchant.merchantId());
        Account from = ledger.createAccount(new NewAccount(tag + "_from", AccountType.ASSET, CurrencyCode.CAD,
                tag + " source", 1_000_000L, Map.of()));
        Account to = ledger.createAccount(new NewAccount(tag + "_to", AccountType.ASSET, CurrencyCode.CAD,
                tag + " target", 1_000_000L, Map.of()));
        return new Transfer("""
                {"from_account":"%s","to_account":"%s","amount_minor":1234,"currency":"CAD"}
                """.formatted(from.id().value(), to.id().value()).strip());
    }

    private record Transfer(String body) {
    }

    private HttpResponse<String> post(AuthTestSupport.NewMerchant merchant, String key, String content)
            throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/v1/ledger/transfers"))
                .header("Authorization", merchant.authorization())
                .header(IdempotencyFilter.KEY_HEADER, key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private int transferEntries(AuthTestSupport.NewMerchant merchant) {
        Integer entries = jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'TRANSFER'", Integer.class, merchant.merchantId().value());
        return entries == null ? 0 : entries;
    }

    private Record idempotencyRow(AuthTestSupport.NewMerchant merchant, String key) {
        return dsl.selectFrom(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS)
                .where(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.merchantId().value())
                        .and(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.KEY.eq(key)))
                .fetchOne();
    }
}
