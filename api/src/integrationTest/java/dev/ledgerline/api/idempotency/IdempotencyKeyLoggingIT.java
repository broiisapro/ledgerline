package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.LogCapture;
import dev.ledgerline.api.web.IdempotencyKeyLoggingFilter;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * The idempotency key never reaches a log line: it is client-chosen, credential-shaped input,
 * so it must never appear in a log line — only a hash prefix may identify it. This drives
 * the success, replay, mismatch and failure paths of the filter against the real
 * {@code POST /v1/ledger/transfers} endpoint and scans every captured message and its logging
 * context with the shared {@link LogCapture}; {@link IdempotencyKeyLoggingFilter} is what puts the
 * hashed key into the context.
 *
 * <p>The failure path (which makes the filter log an error line to inspect) is injected by spying
 * the merchant-scoped ledger service, the same mechanism {@link IdempotencyAtomicityIT} uses.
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
class IdempotencyKeyLoggingIT extends PostgresIT {

    @RegisterExtension
    final LogCapture logs = new LogCapture();

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @MockitoSpyBean
    private MerchantLedgers ledgers;

    private final HttpClient client = HttpClient.newHttpClient();
    private volatile boolean failBeforeResponse;

    @BeforeEach
    void injectFailures() {
        failBeforeResponse = false;
        doAnswer(invocation -> {
            LedgerService real = (LedgerService) invocation.callRealMethod();
            LedgerService faulting = spy(real);
            doAnswer(post -> {
                if (failBeforeResponse) {
                    post.callRealMethod();
                    throw new IllegalStateException("injected failure after the effect");
                }
                return post.callRealMethod();
            }).when(faulting).post(any(EntryRequest.class));
            return faulting;
        }).when(ledgers).forMerchant(any(MerchantId.class));
    }

    @Test
    void theRawIdempotencyKeyNeverAppearsInLogs() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        LedgerService ledger = ledgers.forMerchant(merchant.merchantId());
        Account from = ledger.createAccount(new NewAccount("logs_from", AccountType.ASSET, CurrencyCode.CAD,
                "logs source", 1_000_000L, Map.of()));
        Account to = ledger.createAccount(new NewAccount("logs_to", AccountType.ASSET, CurrencyCode.CAD,
                "logs target", 1_000_000L, Map.of()));
        String body = "{\"from_account\":\"%s\",\"to_account\":\"%s\",\"amount_minor\":1234,\"currency\":\"CAD\"}"
                .formatted(from.id().value(), to.id().value());
        String key = "opaque-key-" + UUID.randomUUID();

        // a failure logs an error line, so there is a captured event to inspect
        failBeforeResponse = true;
        assertEquals(500, post(merchant, key, body));
        failBeforeResponse = false;
        assertEquals(201, post(merchant, key, body));
        assertEquals(201, post(merchant, key, body));
        assertEquals(422, post(merchant, key, body.replace("1234", "9999")));

        assertFalse(logs.text().contains(key), "the raw key must never be logged:\n" + logs.text());
        String hashed = IdempotencyKeyLoggingFilter.hashPrefix(key);
        assertTrue(logs.contexts().stream().anyMatch(context -> hashed.equals(context.get("idempotency_key"))),
                "log lines are correlated by the hashed key instead:\n" + logs.text());
    }

    private int post(AuthTestSupport.NewMerchant merchant, String key, String content)
            throws IOException, InterruptedException {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/v1/ledger/transfers"))
                .header("Authorization", merchant.authorization())
                .header(IdempotencyFilter.KEY_HEADER, key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content))
                .build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }
}
