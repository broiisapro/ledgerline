package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.InMemoryLedger;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.TrialBalance;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The point-in-time proofs of FR-1.7 and FR-1.8, run against both ledger implementations:
 *
 * <ul>
 *   <li>{@code asOfIsInclusive}: an entry whose {@code effective_at} is exactly {@code as_of} is
 *       counted, and an entry one microsecond later is not — the off-by-one this test exists to
 *       catch (the classic-bug list of PRD section 12);</li>
 *   <li>the trial balance nets to zero for every currency and layer at random instants in a
 *       multi-entry scenario, and the two implementations agree row for row.</li>
 * </ul>
 */
class PointInTimeBoundaryTest extends PostgresIT {

    private static final Instant T0 = Instant.parse("2026-10-17T12:00:00Z");
    private static final CurrencyCode CAD = CurrencyCode.CAD;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private LedgerWriter writer;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private ConcurrencyRetryPolicy retryPolicy;

    @Autowired
    private ConcurrencyStrategy strategy;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void asOfIsInclusive() {
        TestClock inMemoryClock = TestClock.at(T0);
        assertAsOfIsInclusive(new InMemoryLedger(inMemoryClock), inMemoryClock);

        TestClock postgresClock = TestClock.at(T0);
        assertAsOfIsInclusive(postgresLedger(postgresClock), postgresClock);
    }

    private void assertAsOfIsInclusive(LedgerService ledger, TestClock clock) {
        Account source = ledger.createAccount(new NewAccount("source", AccountType.ASSET, CAD, "source"));
        Account sink = ledger.createAccount(new NewAccount("sink", AccountType.ASSET, CAD, "sink"));
        Account equity = ledger.createAccount(new NewAccount("opening_equity", AccountType.EQUITY, CAD, "equity"));
        posted(ledger.post(new EntryRequest(EntryType.OPENING, "at T0", List.of(
                new PostingRequest(source.id(), 1000, CAD, Layer.POSTED),
                new PostingRequest(equity.id(), -1000, CAD, Layer.POSTED)))));

        clock.set(T0.plusNanos(1000));
        posted(ledger.post(new EntryRequest(EntryType.TRANSFER, "at T0 + 1µs", List.of(
                new PostingRequest(sink.id(), 500, CAD, Layer.POSTED),
                new PostingRequest(source.id(), -500, CAD, Layer.POSTED)))));

        assertEquals(1000L, ledger.balancesAsOf(source.id(), T0).posted(),
                "the entry at exactly as_of is counted");
        assertEquals(0L, ledger.balancesAsOf(source.id(), T0.minusNanos(1000)).posted(),
                "an entry after as_of is not counted");
        assertEquals(500L, ledger.balancesAsOf(source.id(), T0.plusNanos(1000)).posted());
        assertEquals(500L, ledger.balancesAsOf(source.id(), T0.plusNanos(2000)).posted(),
                "both entries are counted once as_of passes the second one");
        assertEquals(0L, ledger.balancesAsOf(sink.id(), T0).posted());
        assertEquals(500L, ledger.balancesAsOf(sink.id(), T0.plusNanos(1000)).posted());

        Balances atT0 = ledger.balancesAsOf(source.id(), T0);
        assertEquals(T0, atT0.asOf(), "the report is stamped with the requested instant");
        assertEquals(2L, atT0.version(), "the version is the projection's current version");
    }

    @Test
    void trialBalanceNetsToZeroAtRandomInstantsAndBothImplementationsAgree() {
        TestClock inMemoryClock = TestClock.at(T0);
        List<TrialBalance> inMemory = runScenario(new InMemoryLedger(inMemoryClock), inMemoryClock);

        TestClock postgresClock = TestClock.at(T0);
        List<TrialBalance> postgres = runScenario(postgresLedger(postgresClock), postgresClock);

        assertEquals(inMemory, postgres, "the two implementations agree at every sampled instant");
        for (TrialBalance snapshot : postgres) {
            assertTrue(snapshot.balanced(), "every currency and layer nets to zero at every instant");
            snapshot.byCurrency().values().forEach(layers -> layers.values()
                    .forEach(totals -> assertEquals(0L, totals.net())));
        }
    }

    /**
     * A deterministic multi-entry, multi-currency, multi-layer scenario: the same seeded clock
     * progression and the same amounts drive both implementations, and the returned trial balances
     * are sampled at every entry's boundary and at random instants in between.
     */
    private static List<TrialBalance> runScenario(LedgerService ledger, TestClock clock) {
        Account cadAsset = ledger.createAccount(new NewAccount("cad_asset", AccountType.ASSET, CAD, "cad asset"));
        Account cadEquity = ledger.createAccount(new NewAccount("cad_equity", AccountType.EQUITY, CAD, "cad equity"));
        Account usdAsset = ledger.createAccount(new NewAccount("usd_asset", AccountType.ASSET, CurrencyCode.USD,
                "usd asset"));
        Account usdEquity = ledger.createAccount(new NewAccount("usd_equity", AccountType.EQUITY, CurrencyCode.USD,
                "usd equity"));
        posted(ledger.post(new EntryRequest(EntryType.OPENING, "fund cad", List.of(
                new PostingRequest(cadAsset.id(), 1_000_000, CAD, Layer.POSTED),
                new PostingRequest(cadEquity.id(), -1_000_000, CAD, Layer.POSTED)))));
        posted(ledger.post(new EntryRequest(EntryType.OPENING, "fund usd", List.of(
                new PostingRequest(usdAsset.id(), 1_000_000, CurrencyCode.USD, Layer.POSTED),
                new PostingRequest(usdEquity.id(), -1_000_000, CurrencyCode.USD, Layer.POSTED)))));

        Random random = new Random(27);
        List<Instant> boundaries = new ArrayList<>();
        long[] amounts = {1000, 400, 250, 75, 625, 90, 330, 12};
        for (int i = 0; i < amounts.length; i++) {
            clock.advance(Duration.ofNanos(1 + random.nextInt(1_000_000)));
            CurrencyCode currency = i % 2 == 0 ? CAD : CurrencyCode.USD;
            Account asset = currency == CAD ? cadAsset : usdAsset;
            Account equity = currency == CAD ? cadEquity : usdEquity;
            Layer layer = Layer.values()[i % Layer.values().length];
            EntryType type = switch (layer) {
                case POSTED -> EntryType.TRANSFER;
                case PENDING -> EntryType.PAYMENT_CAPTURE;
                case ENCUMBERED -> EntryType.HOLD;
            };
            posted(ledger.post(new EntryRequest(type, "scenario " + i, List.of(
                    new PostingRequest(asset.id(), amounts[i], currency, layer),
                    new PostingRequest(equity.id(), -amounts[i], currency, layer)))));
            boundaries.add(clock.instant());
        }

        List<TrialBalance> snapshots = new ArrayList<>();
        snapshots.add(ledger.trialBalance(Optional.of(T0.minusNanos(1000))));
        for (Instant boundary : boundaries) {
            snapshots.add(ledger.trialBalance(Optional.of(boundary)));
            snapshots.add(ledger.trialBalance(Optional.of(boundary.plusNanos(1000))));
        }
        long spanMicros = Duration.between(T0, clock.instant()).toNanos() / 1000;
        for (int i = 0; i < 8; i++) {
            snapshots.add(ledger.trialBalance(Optional.of(T0.plusNanos(random.nextLong(spanMicros) * 1000))));
        }
        return snapshots;
    }

    private JooqLedgerService postgresLedger(TestClock clock) {
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "point in time");
        return new JooqLedgerService(dsl, writer, clock, retryPolicy, transactions, ids, metrics, strategy)
                .forMerchant(merchant);
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw new AssertionError("rejected: " + rejected.code() + " " + rejected.detail());
        }
        return assertInstanceOf(PostResult.Posted.class, result).entry();
    }
}
