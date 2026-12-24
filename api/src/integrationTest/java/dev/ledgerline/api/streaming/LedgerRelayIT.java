package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.LEDGER_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.WORKER_CURSORS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.LedgerWriter;
import dev.ledgerline.api.outbox.OutboxMode;
import dev.ledgerline.api.outbox.OutboxProperties;
import dev.ledgerline.api.streaming.BrokerSender.Message;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Ids;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Posting;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The journal's way to the broker, against real PostgreSQL and a broker that does what a test tells it to. */
@AutoConfigureMockMvc
class LedgerRelayIT extends PostgresIT {

    private static final Duration LONG = Duration.ofMinutes(10);
    private static final Instant NOON = Instant.parse("2026-11-05T12:00:00Z");

    @Autowired
    private LedgerEntries entries;
    @Autowired
    private LedgerWriter writer;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private WebhookEnvelopeRenderer envelopes;
    @Autowired
    private JsonMapper json;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private Clock clock;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApplicationContext context;

    private final FakeBroker broker = new FakeBroker();
    private AuthTestSupport.NewMerchant merchant;
    private AccountId debit;
    private AccountId credit;

    @BeforeEach
    void startWithNothingToSend() {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        List<String> accounts = jdbc.queryForList(
                "select id from accounts where merchant_id = ? and currency = 'CAD' order by id limit 2",
                String.class, merchant.merchantId().value());
        debit = new AccountId(accounts.get(0));
        credit = new AccountId(accounts.get(1));
        // the database is shared, and other tests leave entries behind
        jdbc.update("""
                insert into ledger_broker_offsets (entry_id, topic, partition_no, record_offset, relayed_at)
                select id, 'test', 0, 0, now() from journal_entries
                on conflict do nothing""");
        jdbc.update("update worker_cursors set cursor = null where name = ?", LedgerRelay.CURSOR_NAME);
    }

    @Test
    void theMessageCarriesTheEntryAsTheApiReturnsIt() throws Exception {
        String entry = append(clock);

        assertEquals(1, relay(100, LONG).relayBatch());

        Message message = broker.received.getFirst();
        assertEquals("ledgerline.ledger.v1", message.topic());
        assertEquals(entry, message.key());
        JsonNode envelope = json.readTree(message.body());
        assertEquals(entry, envelope.get("id").stringValue());
        assertEquals("journal_entry.created", envelope.get("type").stringValue());
        assertEquals(ApiVersion.LATEST.value(), envelope.get("api_version").stringValue());
        String fromTheApi = mockMvc.perform(get("/v1/ledger/entries/{id}", entry)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertEquals(fromTheApi, json.writeValueAsString(envelope.get("data").get("object")));
    }

    @Test
    void aConfirmedEntryIsRecordedWithItsPlaceAndNotSentAgain() {
        String entry = append(clock);
        LedgerRelay relay = relay(100, LONG);

        assertEquals(1, relay.relayBatch());
        assertEquals(0, relay.relayBatch());
        assertEquals(0, relay(100, LONG).relayBatch(), "nor by a new instance");

        assertEquals(List.of(entry), broker.receivedIds());
        Record place = dsl.selectFrom(LEDGER_BROKER_OFFSETS).where(LEDGER_BROKER_OFFSETS.ENTRY_ID.eq(entry)).fetchOne();
        assertEquals("ledgerline.ledger.v1", place.get(LEDGER_BROKER_OFFSETS.TOPIC));
        assertEquals(FakeBroker.PARTITION, place.get(LEDGER_BROKER_OFFSETS.PARTITION_NO));
        assertEquals(broker.offsetOf(entry), place.get(LEDGER_BROKER_OFFSETS.RECORD_OFFSET));
    }

    @Test
    void anUnconfirmedEntryIsNotRecordedAndIsSentNextTime() {
        String refused = append(at(NOON));
        String accepted = append(at(NOON.plusSeconds(1)));
        LedgerRelay relay = relay(100, LONG);
        broker.refuse.add(refused);

        assertThrows(BrokerRelayException.class, relay::relayBatch);
        assertEquals(Set.of(accepted), recorded(refused, accepted));

        broker.refuse.clear();
        broker.received.clear();
        assertEquals(1, relay.relayBatch());
        assertEquals(List.of(refused), broker.receivedIds());
    }

    @Test
    void aBacklogIsSentInBatches() {
        List<String> backlog = List.of(append(at(NOON)), append(at(NOON.plusSeconds(1))),
                append(at(NOON.plusSeconds(2))), append(at(NOON.plusSeconds(3))), append(at(NOON.plusSeconds(4))));
        LedgerRelay relay = relay(2, LONG);

        assertEquals(List.of(2, 2, 1, 0), List.of(relay.relayBatch(), relay.relayBatch(), relay.relayBatch(),
                relay.relayBatch()));

        assertEquals(backlog, broker.receivedIds());
    }

    @Test
    void anEntryThatCommitsAfterALaterOneWasSentIsStillSent() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch mayCommit = new CountDownLatch(1);
        LedgerRelay relay = relay(100, LONG);
        String lateId;
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            Future<String> late = other.submit(() -> transactions.inTransaction(() -> {
                String id = write(at(NOON));
                written.countDown();
                awaitUninterrupted(mayCommit);
                return id;
            }));
            assertTrue(written.await(30, TimeUnit.SECONDS));
            String early = append(at(NOON.plusSeconds(1)));

            relay.relayBatch();
            relay.relayBatch();
            assertEquals(List.of(early), broker.receivedIds());

            mayCommit.countDown();
            lateId = late.get(30, TimeUnit.SECONDS);
        }
        relay.relayBatch();

        assertEquals(lateId, broker.receivedIds().getLast());
        assertEquals(2, broker.received.size());
    }

    /** The clock behind the ids can be moved, so an entry can get an id far below the ones that are sent. */
    @Test
    void anEntryBelowTheCursorIsFoundByTheNextLookFromTheStart() {
        LedgerRelay relay = relay(100, Duration.ZERO);
        String high = append(at(NOON.plus(Duration.ofDays(3650))));
        // from the start, from the cursor, and from the start again, which moves the cursor
        relay.relayBatch();
        relay.relayBatch();
        relay.relayBatch();
        assertEquals(high, cursor());

        String low = append(at(NOON));

        relay.relayBatch();
        assertEquals(List.of(high), broker.receivedIds(), "a look from the cursor doesn't reach it");
        relay.relayBatch();
        assertEquals(List.of(high, low), broker.receivedIds());
    }

    @Test
    void theCursorWaitsForTheSettleTime() {
        LedgerRelay relay = relay(100, LONG);
        append(clock);

        relay.relayBatch();
        relay.relayBatch();

        assertNull(cursor());
    }

    private LedgerRelay relay(int batchSize, Duration settleTime) {
        return new LedgerRelay(entries, dsl, dataSource, transactions, broker, envelopes, json, clock,
                new OutboxProperties(OutboxMode.BOTH, new OutboxProperties.Relay(true, batchSize, 100)),
                new StreamingProperties("unused:9092", 1, Duration.ofSeconds(5), settleTime));
    }

    private static Clock at(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private String append(Clock idClock) {
        return transactions.inTransaction(() -> write(idClock));
    }

    /** A balanced entry whose id has the time of {@code idClock}; needs a transaction. */
    private String write(Clock idClock) {
        EntryId id = Ids.entryId(idClock);
        Instant now = Instant.parse("2026-11-05T12:34:56.789012Z");
        writer.append(new JournalEntry(id, EntryType.OPENING, "relay", now, now, Optional.empty(), "", false,
                Map.of("trace", "t1"), List.of(
                        new Posting(id, debit, 1_000, CurrencyCode.CAD, Layer.POSTED, now),
                        new Posting(id, credit, -1_000, CurrencyCode.CAD, Layer.POSTED, now))), merchant.merchantId());
        return id.value();
    }

    private Set<String> recorded(String... entryIds) {
        return dsl.select(LEDGER_BROKER_OFFSETS.ENTRY_ID).from(LEDGER_BROKER_OFFSETS)
                .where(LEDGER_BROKER_OFFSETS.ENTRY_ID.in(entryIds))
                .fetchSet(LEDGER_BROKER_OFFSETS.ENTRY_ID);
    }

    private String cursor() {
        return dsl.select(WORKER_CURSORS.CURSOR).from(WORKER_CURSORS)
                .where(WORKER_CURSORS.NAME.eq(LedgerRelay.CURSOR_NAME)).fetchOne(WORKER_CURSORS.CURSOR);
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("waited too long");
            }
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }
}
