-- Money requests: a merchant asks a payer for Canadian dollars over the bank rail.
CREATE TABLE money_requests (
    id              text PRIMARY KEY,
    merchant_id     text NOT NULL REFERENCES merchants (id),
    payer_handle    text NOT NULL CHECK (payer_handle <> ''),
    amount_minor    bigint NOT NULL CHECK (amount_minor > 0),
    currency        char(3) NOT NULL DEFAULT 'CAD' CHECK (currency = 'CAD'),
    memo            text,
    status          text NOT NULL DEFAULT 'requested'
                    CHECK (status IN ('requested', 'accepted', 'declined', 'expired', 'cancelled')),
    decline_code    text,
    -- null until the rail has answered
    rail_ref        text UNIQUE,
    -- the pending entry an accepted request posts, and the posted one that settles it
    entry_id        text REFERENCES journal_entries (id),
    posted_entry_id text REFERENCES journal_entries (id),
    expires_at      timestamptz NOT NULL,
    resolved_at     timestamptz,
    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,
    CHECK ((status = 'requested') = (resolved_at IS NULL)),
    CHECK ((status = 'accepted') = (entry_id IS NOT NULL)),
    CHECK (posted_entry_id IS NULL OR status = 'accepted')
);

CREATE INDEX money_requests_merchant_created_idx ON money_requests (merchant_id, created_at DESC, id DESC);
CREATE INDEX money_requests_open_idx ON money_requests (created_at, id) WHERE status = 'requested';

GRANT SELECT, INSERT, UPDATE ON money_requests TO ledgerline_app;

-- The rail sends its own settlement file, so a date can have a card run and a rail run. The older
-- rule of one run per date stays until the code that relies on it no longer does.
ALTER TABLE recon_runs ADD COLUMN run_type text NOT NULL DEFAULT 'card' CHECK (run_type IN ('card', 'rail'));
ALTER TABLE recon_runs ADD CONSTRAINT recon_runs_settlement_date_run_type_key UNIQUE (settlement_date, run_type);

ALTER TABLE settlement_records DROP CONSTRAINT settlement_records_record_type_check;
ALTER TABLE settlement_records ADD CONSTRAINT settlement_records_record_type_check
    CHECK (record_type IN ('CHARGE', 'REFUND', 'DISPUTE', 'DISPUTE_REVERSAL', 'PAYOUT', 'MONEY_REQUEST'));
