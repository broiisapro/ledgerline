package dev.ledgerline.api.failover;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.LedgerlineApplication;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.JooqLedgerService;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A transfer the ledger confirmed is still there after the primary database is lost. The
 * application runs with its {@code failover} profile against a primary and a synchronous standby
 * and keeps writing while three things happen: the replication link breaks, the primary is killed,
 * and the standby takes over.
 *
 * <p>The link breaks first on purpose. A primary that dies with a healthy link has usually sent
 * everything already, so the test would pass with the unsafe setting as well.
 *
 * <p>Run it with {@code -Pledgerline.failover=true}.
 */
@Tag("failover")
class AcknowledgedWriteSurvivesFailoverIT {

    private static final Logger LOG = LoggerFactory.getLogger(AcknowledgedWriteSurvivesFailoverIT.class);
    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final int WRITERS = 4;
    private static final int CONFIRMED_BEFORE = 100;
    private static final int CONFIRMED_AFTER = 20;

    @Test
    void everyConfirmedWriteSurvivesTheLossOfThePrimary() throws Exception {
        Outcome outcome = loseThePrimaryWhileWriting("on");

        assertEquals(Set.of(), outcome.lost(), "confirmed transfers that the new primary does not have");
    }

    /**
     * The proof that the test above can fail: when a commit does not wait for the standby, the same
     * sequence confirms writes that are then gone.
     */
    @Test
    void withoutSynchronousCommitConfirmedWritesAreLost() throws Exception {
        Outcome outcome = loseThePrimaryWhileWriting("local");

        assertFalse(outcome.lost().isEmpty(), "writes confirmed after the link broke never reached the standby");
    }

    private static Outcome loseThePrimaryWhileWriting(String synchronousCommit) throws Exception {
        try (FailoverDatabases databases = new FailoverDatabases(synchronousCommit)) {
            databases.start();
            try (ConfigurableApplicationContext application = start(databases);
                    Writers writers = new Writers(application)) {
                await("the first confirmed transfers", () -> writers.confirmed() >= CONFIRMED_BEFORE);

                databases.cutLink();
                // Long enough for several commits, and well below the driver's 10 s socket timeout,
                // so a commit that is waiting for the standby is still waiting when the primary dies.
                Thread.sleep(1_000);
                databases.killPrimary();
                int confirmedByThePrimary = writers.confirmed();
                databases.promoteStandby();
                await("transfers confirmed by the new primary",
                        () -> writers.confirmed() >= confirmedByThePrimary + CONFIRMED_AFTER);
                writers.stop();

                Outcome outcome = writers.outcome();
                LOG.info("synchronous_commit={}: {} transfers confirmed, {} lost", synchronousCommit,
                        outcome.confirmed(), outcome.lost().size());
                assertTrue(writers.ledger.verifyIntegrity().ok(), "the books must balance after the failover");
                return outcome;
            }
        }
    }

    private static ConfigurableApplicationContext start(FailoverDatabases databases) {
        return new SpringApplicationBuilder(LedgerlineApplication.class)
                .profiles("failover")
                .run("--LEDGERLINE_DB_HOSTS=" + databases.hosts(),
                        "--spring.datasource.username=ledgerline_app",
                        "--spring.datasource.password=" + FailoverDatabases.APP_PASSWORD,
                        "--spring.flyway.user=ledgerline_owner",
                        "--spring.flyway.password=" + FailoverDatabases.OWNER_PASSWORD,
                        "--server.port=0",
                        // Only this test's transfers should write.
                        "--ledgerline.outbox.relay.enabled=false",
                        "--ledgerline.webhooks.dispatcher.enabled=false",
                        "--ledgerline.payments.recovery.enabled=false",
                        "--ledgerline.recon.scheduler.enabled=false",
                        "--ledgerline.payouts.scheduler.enabled=false",
                        "--ledgerline.processor.events.enabled=false",
                        "--ledgerline.ledger.holds.expiry.enabled=false");
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "gave up after 60 s waiting for " + what);
            Thread.sleep(20);
        }
    }

    /** What the writers were told, compared with what the new primary holds. */
    private record Outcome(int confirmed, Set<String> lost) {
    }

    /** Transfers in a loop, each writer between two accounts of its own, noting every confirmed one. */
    private static final class Writers implements AutoCloseable {

        private final LedgerService ledger;
        private final JdbcTemplate jdbc;
        private final MerchantId merchant;
        private final ConcurrentLinkedQueue<String> confirmed = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final ExecutorService threads = Executors.newFixedThreadPool(WRITERS);

        Writers(ConfigurableApplicationContext application) {
            jdbc = application.getBean(JdbcTemplate.class);
            merchant = application.getBean(IdGenerator.class).merchantId();
            jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "failover");
            ledger = application.getBean(JooqLedgerService.class).forMerchant(merchant);

            List<PostingRequest> opening = new ArrayList<>();
            List<AccountId> sources = new ArrayList<>();
            for (int writer = 0; writer < WRITERS; writer++) {
                sources.add(account("source_" + writer, AccountType.ASSET));
                opening.add(new PostingRequest(sources.getLast(), 1_000_000, CAD, Layer.POSTED));
            }
            opening.add(new PostingRequest(account("opening_equity", AccountType.EQUITY), -1_000_000L * WRITERS, CAD,
                    Layer.POSTED));
            assertInstanceOf(PostResult.Posted.class,
                    ledger.post(new EntryRequest(EntryType.OPENING, "opening", opening)));
            for (int writer = 0; writer < WRITERS; writer++) {
                AccountId source = sources.get(writer);
                AccountId target = account("target_" + writer, AccountType.ASSET);
                threads.submit(() -> write(source, target));
            }
        }

        private AccountId account(String code, AccountType type) {
            return ledger.createAccount(new NewAccount(code, type, CAD, code)).id();
        }

        private void write(AccountId source, AccountId target) {
            EntryRequest transfer = new EntryRequest(EntryType.TRANSFER, "failover transfer", List.of(
                    new PostingRequest(target, 1, CAD, Layer.POSTED),
                    new PostingRequest(source, -1, CAD, Layer.POSTED)));
            while (running.get()) {
                try {
                    if (ledger.post(transfer) instanceof PostResult.Posted posted) {
                        confirmed.add(posted.entry().id().value());
                    }
                } catch (RuntimeException unconfirmed) {
                    // No answer means no promise: the write may or may not have happened.
                    pause();
                }
            }
        }

        private static void pause() {
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        int confirmed() {
            return confirmed.size();
        }

        void stop() throws InterruptedException {
            running.set(false);
            threads.shutdown();
            assertTrue(threads.awaitTermination(30, TimeUnit.SECONDS), "the writers must stop");
        }

        Outcome outcome() {
            Set<String> lost = new HashSet<>(confirmed);
            int count = lost.size();
            jdbc.queryForList("SELECT id FROM journal_entries WHERE merchant_id = ?", String.class, merchant.value())
                    .forEach(lost::remove);
            return new Outcome(count, lost);
        }

        @Override
        public void close() {
            running.set(false);
            threads.shutdownNow();
        }
    }
}
