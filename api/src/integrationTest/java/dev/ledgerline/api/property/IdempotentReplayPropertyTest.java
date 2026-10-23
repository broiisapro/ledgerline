package dev.ledgerline.api.property;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.idempotency.IdempotencyFilter;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.ImperativeCommand;
import org.jetbrains.jetCheck.PropertyChecker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * FR-1.25's idempotent-replay property over the real HTTP stack: every generated transfer is sent
 * once (201), replayed with the same key and byte-identical body (201, {@code Idempotent-Replayed:
 * true}, byte-identical response, no second effect), and reused with a mutated body (422,
 * {@code idempotency_key_reused}). Each scenario is one transfer operation; the PR tier runs at
 * least 1,000 of them, and the printed line is the FR-1.25 {@code PROPERTY RUN} format.
 *
 * <p>Random-ported real HTTP (decision G8) because the filter's claim, its replay path and its
 * version-rendered bytes are all container-level behaviour; a mock chain cannot reproduce them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
@Tag("property")
class IdempotentReplayPropertyTest extends PostgresIT {

    private static final long PR_TIER_OPERATIONS = 1_000;
    private static final int ACCOUNTS = 6;
    private static final long OVERDRAFT_LIMIT = 1_000_000L;

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void everyKeyReplaysByteIdenticallyAndAMutatedBodyIsRejected() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        LedgerService ledger = ledgers.forMerchant(merchant.merchantId());
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < ACCOUNTS; i++) {
            accounts.add(ledger.createAccount(new NewAccount("replay_" + i, AccountType.ASSET, CurrencyCode.CAD,
                    "replay account " + i, OVERDRAFT_LIMIT, Map.of())));
        }

        long operations = Long.getLong("ledgerline.prop.replay.ops", PR_TIER_OPERATIONS);
        long seed = Long.getLong("ledgerline.prop.seed", 1L);
        AtomicLong executed = new AtomicLong();

        PropertyChecker.customized()
                .withSeed(seed)
                .withIterationCount((int) operations)
                .silent()
                .checkScenarios(() -> new ReplayScenario(merchant, accounts, executed));

        System.out.println("PROPERTY RUN: " + executed.get() + " operations, " + executed.get()
                + " sequences, seed=" + seed + ", violations=0");
    }

    /** One transfer sent, replayed and mismatched, with the effects re-counted from the journal. */
    private final class ReplayScenario implements ImperativeCommand {

        private final AuthTestSupport.NewMerchant merchant;
        private final List<Account> accounts;
        private final AtomicLong executed;

        private ReplayScenario(AuthTestSupport.NewMerchant merchant, List<Account> accounts, AtomicLong executed) {
            this.merchant = merchant;
            this.accounts = accounts;
            this.executed = executed;
        }

        @Override
        public void performCommand(Environment env) {
            int from = env.generateValue(Generator.integers(0, ACCOUNTS - 1), "source account %d");
            int offset = env.generateValue(Generator.integers(1, ACCOUNTS - 1), "target offset %d");
            int to = (from + offset) % ACCOUNTS;
            long amount = env.generateValue(Generator.integers(1, 10_000).map(Integer::longValue), "amount %d");
            String key = "replay-" + UUID.randomUUID();
            String body = transferBody(from, to, amount);
            int before = transferEntries();

            HttpResponse<String> first = post(key, body);
            assertEquals(201, first.statusCode(), "a fresh key posts: " + first.body());
            assertEquals(before + 1, transferEntries(), "the post committed exactly one effect");

            HttpResponse<String> replay = post(key, body);
            assertEquals(201, replay.statusCode(), "the replay answers the stored response: " + replay.body());
            assertEquals("true", replay.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null),
                    "the replay is marked");
            assertEquals(first.body(), replay.body(), "the replay is byte-identical");
            assertEquals(before + 1, transferEntries(), "a replay must not add an effect");

            HttpResponse<String> mismatch = post(key, transferBody(from, to, amount + 1));
            assertEquals(422, mismatch.statusCode(), "a reused key with a new body is rejected: " + mismatch.body());
            assertTrue(mismatch.body().contains("idempotency_key_reused"), mismatch.body());
            assertEquals(before + 1, transferEntries(), "a mismatch must not add an effect");

            executed.incrementAndGet();
        }

        private String transferBody(int from, int to, long amount) {
            return "{\"from_account\":\"%s\",\"to_account\":\"%s\",\"amount_minor\":%d,\"currency\":\"CAD\"}"
                    .formatted(accounts.get(from).id().value(), accounts.get(to).id().value(), amount);
        }

        private HttpResponse<String> post(String key, String content) {
            try {
                return client.send(HttpRequest.newBuilder(
                                URI.create("http://localhost:" + port + "/v1/ledger/transfers"))
                        .header("Authorization", merchant.authorization())
                        .header(IdempotencyFilter.KEY_HEADER, key)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(content))
                        .build(), HttpResponse.BodyHandlers.ofString());
            } catch (IOException | InterruptedException failure) {
                throw new IllegalStateException("the replay property could not reach the API", failure);
            }
        }

        private int transferEntries() {
            Integer entries = jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
                    + "and type = 'TRANSFER'", Integer.class, merchant.merchantId().value());
            return entries == null ? 0 : entries;
        }
    }
}
