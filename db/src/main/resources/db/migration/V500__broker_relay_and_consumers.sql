-- What the optional message broker needs to remember.
--
-- The relays publish outbox events and journal entries, and record each one with the place the
-- broker gave it. Whatever has no record yet still has to be sent. A cursor alone would lose work:
-- ids and sequence numbers are taken before the commit, so a row can become visible after a later
-- one was already relayed. How far back a relay has to look is a row in worker_cursors.
--
-- A place is not unique on purpose: a broker that was recreated starts again at offset 0, and that
-- must not stop the relay.

CREATE TABLE outbox_broker_offsets (
    event_id      text PRIMARY KEY REFERENCES outbox_events (id),
    topic         text NOT NULL,
    partition_no  integer NOT NULL CHECK (partition_no >= 0),
    record_offset bigint NOT NULL CHECK (record_offset >= 0),
    relayed_at    timestamptz NOT NULL
);

CREATE TABLE ledger_broker_offsets (
    entry_id      text PRIMARY KEY REFERENCES journal_entries (id),
    topic         text NOT NULL,
    partition_no  integer NOT NULL CHECK (partition_no >= 0),
    record_offset bigint NOT NULL CHECK (record_offset >= 0),
    relayed_at    timestamptz NOT NULL
);

-- An event can be delivered twice. A consumer that already has it here skips it.
CREATE TABLE consumer_dedupe (
    consumer    text NOT NULL,
    event_id    text NOT NULL,
    consumed_at timestamptz NOT NULL,
    PRIMARY KEY (consumer, event_id)
);

-- Where a consumer continues after a restart, saved in the same transaction as the rows it wrote.
CREATE TABLE consumer_offsets (
    consumer      text NOT NULL,
    topic         text NOT NULL,
    partition_no  integer NOT NULL CHECK (partition_no >= 0),
    next_offset   bigint NOT NULL CHECK (next_offset >= 0),
    -- when the last event it handled happened, for measuring the delay
    last_event_at timestamptz,
    updated_at    timestamptz NOT NULL,
    PRIMARY KEY (consumer, topic, partition_no)
);

GRANT SELECT, INSERT ON outbox_broker_offsets, ledger_broker_offsets TO ledgerline_app;
-- DELETE, because a rebuild has to handle every event again
GRANT SELECT, INSERT, DELETE ON consumer_dedupe TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON consumer_offsets TO ledgerline_app;
