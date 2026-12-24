package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.LEDGER_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.WORKER_CURSORS;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.LedgerEntries.MerchantEntry;
import dev.ledgerline.api.outbox.OutboxProperties;
import dev.ledgerline.api.streaming.BrokerSender.Confirmed;
import dev.ledgerline.api.streaming.BrokerSender.Message;
import dev.ledgerline.api.streaming.BrokerSender.Outcome;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.web.ledger.JournalEntryResponse;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.JournalEntry;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes the journal to the ledger topic: one message per entry, with the entry as the API
 * returns it when it is new, in the envelope every other message has. The entry's id is both the
 * message's id and its key.
 *
 * <p>As in {@link BrokerRelay}, an entry is recorded only after the broker has confirmed it, so
 * nothing is lost and an entry can arrive twice. Order needs no care, because an entry never
 * changes: every key has one message.
 *
 * <p><b>Where it looks.</b> It goes through the unsent entries by id, in passes. An id is taken
 * before its transaction commits, so an entry can appear below one that is already sent. A pass
 * therefore starts at a cursor that is at least a settle time old. An id also has the time of the
 * application's clock, which a demo can move, so an entry can even appear below that cursor. For
 * those, one pass per settle time starts at the beginning of the journal.
 */
@Component
public class LedgerRelay implements BatchRelay {

    static final String CURSOR_NAME = "broker_relay_ledger";
    static final String EVENT_TYPE = "journal_entry.created";

    private static final long LOCK_KEY = 5_920_146_002L;

    private final LedgerEntries entries;
    private final DSLContext dsl;
    private final RelayLock lock;
    private final TransactionHelper transactions;
    private final BrokerSender sender;
    private final WebhookEnvelopeRenderer envelopes;
    private final JsonMapper json;
    private final Clock clock;
    private final int batchSize;
    private final long settleNanos;

    /** How far the current pass has come; empty at the beginning of the journal. */
    private Optional<EntryId> position = Optional.empty();
    private boolean passFromTheStart = true;
    /** The highest entry on the broker when the last pass from the start ended, and that moment. */
    private Optional<EntryId> candidate = Optional.empty();
    private long candidateSeenAt;

    LedgerRelay(LedgerEntries entries, DSLContext dsl, DataSource dataSource, TransactionHelper transactions,
            BrokerSender sender, WebhookEnvelopeRenderer envelopes, JsonMapper json, Clock clock,
            OutboxProperties outbox, StreamingProperties streaming) {
        this.entries = entries;
        this.dsl = dsl;
        this.lock = new RelayLock(dataSource, LOCK_KEY);
        this.transactions = transactions;
        this.sender = sender;
        this.envelopes = envelopes;
        this.json = json;
        this.clock = clock;
        this.batchSize = outbox.relay().batchSize();
        this.settleNanos = streaming.settleTime().toNanos();
    }

    @Override
    public String name() {
        return "ledger";
    }

    @Override
    public synchronized int relayBatch() {
        return lock.whileNoOtherInstanceRelays(() -> {
            List<MerchantEntry> unsent = entries.withoutBrokerOffset(position, batchSize);
            if (!unsent.isEmpty()) {
                Outcome outcome = sender.send(unsent.stream().map(this::message).toList());
                record(outcome.confirmed());
                if (outcome.confirmed().size() < unsent.size()) {
                    throw new BrokerRelayException(unsent.size() - outcome.confirmed().size(),
                            outcome.failure().orElse(null));
                }
                position = Optional.of(unsent.getLast().entry().id());
            }
            if (unsent.size() < batchSize) {
                startNextPass();
            }
            return unsent.size();
        });
    }

    private Message message(MerchantEntry unsent) {
        JournalEntry entry = unsent.entry();
        String id = entry.id().value();
        // never "reversed by": the entry was sent without it, and the reversal is a message of its own
        String object = json.writeValueAsString(
                JournalEntryResponse.from(entry, unsent.merchant(), Optional.empty()));
        return new Message(id, Topics.LEDGER, id,
                envelopes.render(id, EVENT_TYPE, object, entry.createdAt(), ApiVersion.LATEST));
    }

    private void record(List<Confirmed> confirmed) {
        if (confirmed.isEmpty()) {
            return;
        }
        OffsetDateTime now = now();
        transactions.inTransaction(() -> {
            for (Confirmed place : confirmed) {
                dsl.insertInto(LEDGER_BROKER_OFFSETS)
                        .columns(LEDGER_BROKER_OFFSETS.ENTRY_ID, LEDGER_BROKER_OFFSETS.TOPIC,
                                LEDGER_BROKER_OFFSETS.PARTITION_NO, LEDGER_BROKER_OFFSETS.RECORD_OFFSET,
                                LEDGER_BROKER_OFFSETS.RELAYED_AT)
                        .values(place.message().id(), place.message().topic(), place.partition(), place.offset(), now)
                        // another instance sent it as well
                        .onConflictDoNothing()
                        .execute();
            }
        });
    }

    /**
     * After a pass from the start, everything that had committed is sent. What was the highest entry
     * a settle time earlier is then a safe cursor: whatever took a lower id before that moment has
     * committed or rolled back since.
     */
    private void startNextPass() {
        long now = System.nanoTime();
        if (passFromTheStart) {
            candidate.ifPresent(this::saveCursor);
            candidate = Optional.ofNullable(dsl.select(DSL.max(LEDGER_BROKER_OFFSETS.ENTRY_ID))
                    .from(LEDGER_BROKER_OFFSETS).fetchOne(0, String.class)).map(EntryId::new);
            candidateSeenAt = now;
            passFromTheStart = false;
        } else {
            passFromTheStart = now - candidateSeenAt >= settleNanos;
        }
        position = passFromTheStart ? Optional.empty() : cursor();
    }

    private Optional<EntryId> cursor() {
        return dsl.select(WORKER_CURSORS.CURSOR).from(WORKER_CURSORS)
                .where(WORKER_CURSORS.NAME.eq(CURSOR_NAME))
                .fetchOptional(WORKER_CURSORS.CURSOR)
                .map(EntryId::new);
    }

    private void saveCursor(EntryId entry) {
        dsl.insertInto(WORKER_CURSORS)
                .columns(WORKER_CURSORS.NAME, WORKER_CURSORS.CURSOR, WORKER_CURSORS.UPDATED_AT)
                .values(CURSOR_NAME, entry.value(), now())
                .onConflict(WORKER_CURSORS.NAME)
                .doUpdate()
                .set(WORKER_CURSORS.CURSOR, entry.value())
                .set(WORKER_CURSORS.UPDATED_AT, now())
                .execute();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
