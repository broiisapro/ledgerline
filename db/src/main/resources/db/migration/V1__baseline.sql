-- Ledgerline V1 baseline: the complete Phase 1 schema.
--
-- Runs as ledgerline_owner, which owns the schema (docker/postgres/init/01-roles.sql). This
-- migration is forward-only: it is never edited after merge. Later workstreams add migrations in
-- their reserved ranges (ledger V100-199, correctness infrastructure V200-299, payments V300-399,
-- reconciliation V400-499, Phase 2+ V500+), because every PR that touches this file would have to
-- regenerate the committed jOOQ code.
--
-- Two invariants are enforced here rather than only in the application:
--
--   * every entry balances per currency per layer (FR-1.2), by a DEFERRABLE INITIALLY DEFERRED
--     constraint trigger. PostgreSQL constraint triggers are always FOR EACH ROW and cannot use
--     transition tables, so the function re-checks the whole entry at commit time; the index on
--     postings(entry_id) keeps that cheap (decision K2).
--   * the journal is append-only (FR-1.3): UPDATE, DELETE and TRUNCATE are rejected by trigger for
--     every role, and the application role has no such privilege in the first place.
--
-- Grant policy: every table is granted explicitly, there are no ALTER DEFAULT PRIVILEGES, and
-- nothing gets DELETE. A later migration that creates a table must grant on it in the same file.

-- ---------------------------------------------------------------- prerequisites

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledgerline_owner')
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledgerline_app') THEN
        RAISE EXCEPTION 'roles ledgerline_owner and ledgerline_app must exist; run docker/postgres/init/01-roles.sql first';
    END IF;
END
$$;

-- ---------------------------------------------------------------- merchants and access

CREATE TABLE merchants (
    id                  text PRIMARY KEY,
    name                text NOT NULL,
    status              text NOT NULL DEFAULT 'active',
    fee_bps             integer NOT NULL DEFAULT 290 CHECK (fee_bps >= 0),
    fixed_fee_minor     bigint NOT NULL DEFAULT 30 CHECK (fixed_fee_minor >= 0),
    -- 'keep_fees' (default, FR-1.15) or 'return_fees'
    refund_fee_policy   text NOT NULL DEFAULT 'keep_fees',
    -- recorded default for a chargeback fee; configurable per merchant
    dispute_fee_minor   bigint NOT NULL DEFAULT 1500 CHECK (dispute_fee_minor >= 0),
    default_api_version text NOT NULL DEFAULT '2026-11-01',
    payout_mode         text NOT NULL DEFAULT 'manual',
    created_at          timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE users (
    id            text PRIMARY KEY,
    merchant_id   text NOT NULL REFERENCES merchants (id),
    email         text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE api_keys (
    id             text PRIMARY KEY,
    merchant_id    text NOT NULL REFERENCES merchants (id),
    key_hash       bytea NOT NULL UNIQUE,
    display_prefix text NOT NULL,
    api_version    text NOT NULL DEFAULT '2026-11-01',
    created_at     timestamptz NOT NULL DEFAULT now(),
    last_used_at   timestamptz,
    revoked_at     timestamptz,
    rolled_from_id text REFERENCES api_keys (id)
);

CREATE INDEX api_keys_merchant_idx ON api_keys (merchant_id);

-- ---------------------------------------------------------------- chart of accounts

-- merchant_id is null for system accounts (holds_contra, fx_position, ...). NULLS NOT DISTINCT
-- keeps (code, currency) unique for those too, which plain uniqueness would not.
CREATE TABLE accounts (
    id                    text PRIMARY KEY,
    merchant_id           text REFERENCES merchants (id),
    code                  text NOT NULL,
    type                  text NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    currency              char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    name                  text NOT NULL,
    overdraft_limit_minor bigint NOT NULL DEFAULT 0 CHECK (overdraft_limit_minor >= 0),
    metadata              jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at            timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, currency),
    UNIQUE NULLS NOT DISTINCT (merchant_id, code, currency)
);

CREATE INDEX accounts_merchant_idx ON accounts (merchant_id, code);

-- ---------------------------------------------------------------- journal

CREATE TABLE journal_entries (
    id                text PRIMARY KEY,
    merchant_id       text REFERENCES merchants (id),
    type              text NOT NULL CHECK (type IN ('TRANSFER', 'PAYMENT_CAPTURE', 'SETTLEMENT', 'REFUND',
                                                    'DISPUTE_DEBIT', 'DISPUTE_REVERSAL', 'PAYOUT', 'HOLD',
                                                    'HOLD_RELEASE', 'FX_CONVERSION', 'REVERSAL',
                                                    'PROCESSOR_ADJUSTMENT', 'OPENING')),
    description       text NOT NULL DEFAULT '',
    effective_at      timestamptz NOT NULL,
    reverses_entry_id text UNIQUE REFERENCES journal_entries (id),
    reversal_reason   text NOT NULL DEFAULT '',
    forced            boolean NOT NULL DEFAULT false,
    metadata          jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at        timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX journal_entries_merchant_effective_idx ON journal_entries (merchant_id, effective_at DESC, id DESC);
CREATE INDEX journal_entries_type_idx ON journal_entries (type);

CREATE TABLE postings (
    id           text PRIMARY KEY,
    entry_id     text NOT NULL REFERENCES journal_entries (id),
    account_id   text NOT NULL,
    currency     char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    layer        text NOT NULL CHECK (layer IN ('POSTED', 'PENDING', 'ENCUMBERED')),
    amount_minor bigint NOT NULL CHECK (amount_minor <> 0),
    effective_at timestamptz NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    -- A posting is always in its account's currency, and the composite foreign key is what makes
    -- that a database rule rather than a convention.
    FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency)
);

CREATE INDEX postings_entry_idx ON postings (entry_id);
CREATE INDEX postings_account_effective_idx ON postings (account_id, effective_at);

-- The balance projection. Optimistic concurrency updates one row per touched account with
-- UPDATE ... WHERE account_id = ? AND version = ? (FR-1.17); posted, pending_delta and encumbered
-- hold signed sums, so the projection is a straight aggregate of the postings.
CREATE TABLE account_balances (
    account_id        text PRIMARY KEY,
    currency          char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    posted            bigint NOT NULL DEFAULT 0,
    pending_delta     bigint NOT NULL DEFAULT 0,
    encumbered        bigint NOT NULL DEFAULT 0,
    version           bigint NOT NULL DEFAULT 0,
    last_effective_at timestamptz NOT NULL DEFAULT 'epoch',
    FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency)
);

CREATE TABLE holds (
    id                    text PRIMARY KEY,
    merchant_id           text REFERENCES merchants (id),
    account_id            text NOT NULL REFERENCES accounts (id),
    currency              char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    amount_minor          bigint NOT NULL CHECK (amount_minor > 0),
    status                text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'released', 'captured', 'expired')),
    expires_at            timestamptz,
    hold_entry_id         text REFERENCES journal_entries (id),
    release_entry_id      text REFERENCES journal_entries (id),
    capture_entry_id      text REFERENCES journal_entries (id),
    captured_amount_minor bigint NOT NULL DEFAULT 0 CHECK (captured_amount_minor >= 0),
    created_at            timestamptz NOT NULL DEFAULT now(),
    updated_at            timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX holds_account_status_idx ON holds (account_id, status);
CREATE INDEX holds_expiry_idx ON holds (expires_at) WHERE status = 'active';

-- ---------------------------------------------------------------- payment intents

CREATE TABLE payment_intents (
    id                    text PRIMARY KEY,
    merchant_id           text NOT NULL REFERENCES merchants (id),
    amount_minor          bigint NOT NULL CHECK (amount_minor > 0),
    currency              char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    status                text NOT NULL DEFAULT 'requires_payment_method'
                          CHECK (status IN ('requires_payment_method', 'processing', 'succeeded', 'failed',
                                            'canceled', 'partially_refunded', 'refunded', 'disputed', 'dispute_lost')),
    description           text NOT NULL DEFAULT '',
    metadata              jsonb NOT NULL DEFAULT '{}'::jsonb,
    -- only the brand and last four digits are ever stored (FR-1.11)
    pm_brand              text,
    pm_last4              char(4),
    pm_exp_month          integer CHECK (pm_exp_month BETWEEN 1 AND 12),
    pm_exp_year           integer,
    failure_code          text,
    processor_outcome     text CHECK (processor_outcome IN ('pending', 'approved', 'declined', 'unknown')),
    fee_minor             bigint CHECK (fee_minor >= 0),
    amount_captured_minor bigint NOT NULL DEFAULT 0 CHECK (amount_captured_minor >= 0),
    amount_refunded_minor bigint NOT NULL DEFAULT 0 CHECK (amount_refunded_minor >= 0),
    status_before_dispute text,
    capture_entry_id      text REFERENCES journal_entries (id),
    settlement_entry_id   text REFERENCES journal_entries (id),
    version               bigint NOT NULL DEFAULT 0,
    created_at            timestamptz NOT NULL DEFAULT now(),
    updated_at            timestamptz NOT NULL DEFAULT now(),
    CHECK (amount_refunded_minor <= amount_captured_minor)
);

CREATE INDEX payment_intents_merchant_created_idx ON payment_intents (merchant_id, created_at DESC, id DESC);
CREATE INDEX payment_intents_merchant_status_idx ON payment_intents (merchant_id, status);
CREATE INDEX payment_intents_recovery_idx ON payment_intents (status) WHERE processor_outcome = 'unknown';

CREATE TABLE payment_intent_transitions (
    id                text PRIMARY KEY,
    payment_intent_id text NOT NULL REFERENCES payment_intents (id),
    from_status       text,
    to_status         text NOT NULL,
    action            text NOT NULL,
    actor             text NOT NULL CHECK (actor IN ('api', 'system', 'processor', 'dashboard')),
    reason            text NOT NULL DEFAULT '',
    occurred_at       timestamptz NOT NULL
);

CREATE INDEX payment_intent_transitions_pi_idx ON payment_intent_transitions (payment_intent_id, occurred_at, id);

-- Every call to the processor, with the deterministic idempotency key it used. outcome = 'unknown'
-- plus next_lookup_at is the work queue of the recovery worker (FR-1.14).
CREATE TABLE processor_attempts (
    id                        text PRIMARY KEY,
    object_type               text NOT NULL CHECK (object_type IN ('payment_intent', 'refund', 'payout')),
    object_id                 text NOT NULL,
    kind                      text NOT NULL CHECK (kind IN ('charge', 'refund', 'payout', 'lookup')),
    attempt_no                integer NOT NULL CHECK (attempt_no > 0),
    processor_idempotency_key text NOT NULL UNIQUE,
    outcome                   text NOT NULL DEFAULT 'pending'
                              CHECK (outcome IN ('pending', 'approved', 'declined', 'unknown')),
    processor_ref             text,
    processor_fee_minor       bigint,
    decline_code              text,
    latency_ms                integer,
    error_class               text,
    lookup_attempts           integer NOT NULL DEFAULT 0 CHECK (lookup_attempts >= 0),
    next_lookup_at            timestamptz,
    created_at                timestamptz NOT NULL DEFAULT now(),
    completed_at              timestamptz
);

CREATE INDEX processor_attempts_object_idx ON processor_attempts (object_type, object_id);
CREATE INDEX processor_attempts_recovery_idx ON processor_attempts (next_lookup_at) WHERE outcome = 'unknown';
CREATE UNIQUE INDEX processor_attempts_object_attempt_idx
    ON processor_attempts (object_type, object_id, kind, attempt_no);

CREATE TABLE refunds (
    id                  text PRIMARY KEY,
    merchant_id         text NOT NULL REFERENCES merchants (id),
    payment_intent_id   text NOT NULL REFERENCES payment_intents (id),
    amount_minor        bigint NOT NULL CHECK (amount_minor > 0),
    currency            char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    reason              text NOT NULL DEFAULT '',
    status              text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'succeeded', 'failed')),
    processor_ref       text,
    entry_id            text REFERENCES journal_entries (id),
    settlement_entry_id text REFERENCES journal_entries (id),
    created_at          timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX refunds_payment_intent_idx ON refunds (payment_intent_id);
CREATE INDEX refunds_merchant_created_idx ON refunds (merchant_id, created_at DESC);

CREATE TABLE disputes (
    id                    text PRIMARY KEY,
    merchant_id           text NOT NULL REFERENCES merchants (id),
    payment_intent_id     text NOT NULL REFERENCES payment_intents (id),
    processor_dispute_ref text NOT NULL UNIQUE,
    amount_minor          bigint NOT NULL CHECK (amount_minor > 0),
    fee_minor             bigint NOT NULL DEFAULT 0 CHECK (fee_minor >= 0),
    currency              char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    status                text NOT NULL DEFAULT 'opened' CHECK (status IN ('opened', 'won', 'lost')),
    opened_entry_id       text REFERENCES journal_entries (id),
    resolution_entry_id   text REFERENCES journal_entries (id),
    opened_at             timestamptz NOT NULL,
    resolved_at           timestamptz
);

CREATE INDEX disputes_payment_intent_idx ON disputes (payment_intent_id);

-- ---------------------------------------------------------------- payouts

CREATE TABLE payouts (
    id            text PRIMARY KEY,
    merchant_id   text NOT NULL REFERENCES merchants (id),
    currency      char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    amount_minor  bigint NOT NULL CHECK (amount_minor > 0),
    payout_date   date NOT NULL,
    status        text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'paid', 'failed')),
    hold_id       text REFERENCES holds (id),
    processor_ref text,
    entry_id      text REFERENCES journal_entries (id),
    failure_code  text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    -- two concurrent runs for the same merchant, currency and day produce exactly one payout (FR-1.16)
    UNIQUE (merchant_id, currency, payout_date)
);

CREATE TABLE payout_schedules (
    merchant_id text PRIMARY KEY REFERENCES merchants (id),
    mode        text NOT NULL DEFAULT 'manual' CHECK (mode IN ('daily', 'manual')),
    time_utc    time,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CHECK ((mode = 'manual') = (time_utc IS NULL))
);

-- ---------------------------------------------------------------- FX

CREATE TABLE fx_quotes (
    id                  text PRIMARY KEY,
    merchant_id         text NOT NULL REFERENCES merchants (id),
    from_currency       char(3) NOT NULL CHECK (from_currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    to_currency         char(3) NOT NULL CHECK (to_currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    from_amount_minor   bigint NOT NULL CHECK (from_amount_minor > 0),
    to_amount_minor     bigint NOT NULL CHECK (to_amount_minor > 0),
    rate                numeric(20, 8) NOT NULL CHECK (rate > 0),
    source              text NOT NULL DEFAULT 'fixed' CHECK (source IN ('fixed', 'boc-valet')),
    expires_at          timestamptz NOT NULL,
    used_at             timestamptz,
    conversion_entry_id text REFERENCES journal_entries (id),
    created_at          timestamptz NOT NULL DEFAULT now(),
    CHECK (from_currency <> to_currency)
);

CREATE INDEX fx_quotes_merchant_idx ON fx_quotes (merchant_id, created_at DESC);
CREATE INDEX fx_quotes_expiry_idx ON fx_quotes (expires_at) WHERE used_at IS NULL;

-- ---------------------------------------------------------------- idempotency

-- Claimed in its own short transaction with INSERT ... ON CONFLICT DO NOTHING and a lease in
-- locked_until; the response is stored by complete() inside the business transaction (decision K3).
CREATE TABLE idempotency_keys (
    merchant_id      text NOT NULL REFERENCES merchants (id),
    key              text NOT NULL,
    fingerprint      text NOT NULL,
    state            text NOT NULL DEFAULT 'in_progress' CHECK (state IN ('in_progress', 'completed')),
    request_method   text NOT NULL,
    request_path     text NOT NULL,
    response_status  integer,
    response_headers jsonb,
    response_body    bytea,
    locked_until     timestamptz,
    expires_at       timestamptz NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    completed_at     timestamptz,
    PRIMARY KEY (merchant_id, key)
);

CREATE INDEX idempotency_keys_expiry_idx ON idempotency_keys (expires_at);

-- ---------------------------------------------------------------- outbox and webhooks

CREATE TABLE outbox_events (
    seq            bigserial PRIMARY KEY,
    id             text NOT NULL UNIQUE,
    merchant_id    text REFERENCES merchants (id),
    type           text NOT NULL,
    aggregate_type text NOT NULL,
    aggregate_id   text NOT NULL,
    api_object     jsonb NOT NULL,
    occurred_at    timestamptz NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    relayed_at     timestamptz
);

-- the relay claims the oldest unrelayed batch with FOR UPDATE SKIP LOCKED (decision K4)
CREATE INDEX outbox_events_pending_idx ON outbox_events (seq) WHERE relayed_at IS NULL;
CREATE INDEX outbox_events_aggregate_idx ON outbox_events (aggregate_type, aggregate_id);

CREATE TABLE webhook_endpoints (
    id                   text PRIMARY KEY,
    merchant_id          text NOT NULL REFERENCES merchants (id),
    url                  text NOT NULL,
    enabled_events       text[] NOT NULL DEFAULT '{}',
    api_version          text NOT NULL DEFAULT '2026-11-01',
    secret_enc           bytea NOT NULL,
    status               text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'disabled')),
    consecutive_failures integer NOT NULL DEFAULT 0 CHECK (consecutive_failures >= 0),
    disabled_at          timestamptz,
    created_at           timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX webhook_endpoints_merchant_idx ON webhook_endpoints (merchant_id);

CREATE TABLE webhook_deliveries (
    id              text PRIMARY KEY,
    endpoint_id     text NOT NULL REFERENCES webhook_endpoints (id),
    event_id        text NOT NULL REFERENCES outbox_events (id),
    status          text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'delivered', 'failed')),
    attempt_count   integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at timestamptz,
    last_attempt_at timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (endpoint_id, event_id)
);

CREATE INDEX webhook_deliveries_due_idx ON webhook_deliveries (next_attempt_at) WHERE status = 'pending';

CREATE TABLE webhook_attempts (
    id               text PRIMARY KEY,
    delivery_id      text NOT NULL REFERENCES webhook_deliveries (id),
    attempt_no       integer NOT NULL CHECK (attempt_no > 0),
    requested_at     timestamptz NOT NULL,
    status_code      integer,
    latency_ms       integer,
    response_excerpt text,
    error_class      text
);

CREATE INDEX webhook_attempts_delivery_idx ON webhook_attempts (delivery_id, attempt_no);

-- ---------------------------------------------------------------- reconciliation

CREATE TABLE recon_runs (
    id              text PRIMARY KEY,
    settlement_date date NOT NULL UNIQUE,
    status          text NOT NULL DEFAULT 'running',
    file_sha256     text,
    matched_count   integer NOT NULL DEFAULT 0 CHECK (matched_count >= 0),
    breaks_count    integer NOT NULL DEFAULT 0 CHECK (breaks_count >= 0),
    summary         jsonb NOT NULL DEFAULT '{}'::jsonb,
    started_at      timestamptz NOT NULL DEFAULT now(),
    completed_at    timestamptz
);

CREATE TABLE recon_breaks (
    id               text PRIMARY KEY,
    run_id           text NOT NULL REFERENCES recon_runs (id),
    type             text NOT NULL CHECK (type IN ('MISSING_IN_LEDGER', 'MISSING_IN_SETTLEMENT', 'DUPLICATE', 'AMOUNT_MISMATCH')),
    processor_ref    text,
    ledger_object_id text,
    settlement_side  jsonb,
    ledger_side      jsonb,
    detail           text NOT NULL DEFAULT ''
);

CREATE INDEX recon_breaks_run_idx ON recon_breaks (run_id, type);

CREATE TABLE settlement_records (
    id                   text PRIMARY KEY,
    run_id               text REFERENCES recon_runs (id),
    settlement_date      date NOT NULL,
    record_type          text NOT NULL CHECK (record_type IN ('CHARGE', 'REFUND', 'DISPUTE', 'DISPUTE_REVERSAL', 'PAYOUT')),
    processor_ref        text NOT NULL,
    idempotency_key      text,
    ledgerline_object_id text,
    merchant_ref         text,
    currency             char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    gross_minor          bigint NOT NULL,
    processor_fee_minor  bigint NOT NULL,
    net_minor            bigint NOT NULL,
    occurred_at          timestamptz NOT NULL,
    matched_entry_id     text REFERENCES journal_entries (id)
);

-- deliberate: no unique constraint on processor_ref, because a duplicate in the file is itself a
-- break type that has to be stored to be reported (FR-1.24)
CREATE INDEX settlement_records_date_idx ON settlement_records (settlement_date, record_type);
CREATE INDEX settlement_records_ref_idx ON settlement_records (processor_ref);
CREATE INDEX settlement_records_run_idx ON settlement_records (run_id);

-- ---------------------------------------------------------------- platform

CREATE TABLE system_settings (
    key        text PRIMARY KEY,
    value      jsonb NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE worker_cursors (
    name       text PRIMARY KEY,
    cursor     text,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------- database-enforced invariants

-- FR-1.2. A constraint trigger can only be FOR EACH ROW and cannot use transition tables, so a
-- statement-level check cannot be deferred to commit; the function therefore re-checks the whole
-- entry instead of only the inserted row (decision K2).
CREATE FUNCTION ledgerline_balanced_entry_check() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    offending_currency text;
    offending_layer    text;
    offending_total    bigint;
BEGIN
    SELECT currency, layer, SUM(amount_minor)
      INTO offending_currency, offending_layer, offending_total
      FROM postings
     WHERE entry_id = NEW.entry_id
     GROUP BY currency, layer
    HAVING SUM(amount_minor) <> 0
     LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION USING
            ERRCODE = '23514',
            MESSAGE = 'ledgerline: unbalanced entry ' || NEW.entry_id,
            DETAIL  = format('postings in %s/%s sum to %s instead of zero',
                             offending_currency, offending_layer, offending_total);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER postings_balanced_ct
    AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION ledgerline_balanced_entry_check();

-- FR-1.2, second half: an entry is not complete until it has at least two postings.
CREATE FUNCTION ledgerline_two_postings_check() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    posting_count integer;
BEGIN
    SELECT count(*) INTO posting_count FROM postings WHERE entry_id = NEW.id;
    IF posting_count < 2 THEN
        RAISE EXCEPTION USING
            ERRCODE = '23514',
            MESSAGE = 'ledgerline: unbalanced entry ' || NEW.id,
            DETAIL  = format('entry has %s posting(s); every entry needs at least 2', posting_count);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_entries_two_postings_ct
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION ledgerline_two_postings_check();

-- FR-1.3. UPDATE and DELETE are row-level, TRUNCATE is statement-level because PostgreSQL has no
-- row-level TRUNCATE. Applies to every role, the owner included.
CREATE FUNCTION ledgerline_forbid_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION USING
        MESSAGE = 'ledgerline: journal is append-only',
        DETAIL  = format('%s on %s is rejected; post a reversing entry instead', TG_OP, TG_TABLE_NAME);
END;
$$;

CREATE TRIGGER forbid_mutation
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW
    EXECUTE FUNCTION ledgerline_forbid_mutation();

CREATE TRIGGER forbid_mutation_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT
    EXECUTE FUNCTION ledgerline_forbid_mutation();

CREATE TRIGGER forbid_mutation
    BEFORE UPDATE OR DELETE ON postings
    FOR EACH ROW
    EXECUTE FUNCTION ledgerline_forbid_mutation();

CREATE TRIGGER forbid_mutation_truncate
    BEFORE TRUNCATE ON postings
    FOR EACH STATEMENT
    EXECUTE FUNCTION ledgerline_forbid_mutation();

-- ---------------------------------------------------------------- grants

-- The journal is append-only for the application role as well: SELECT and INSERT, never UPDATE,
-- DELETE or TRUNCATE, so those statements fail with 42501 before any trigger is reached.
GRANT SELECT, INSERT ON journal_entries TO ledgerline_app;
GRANT SELECT, INSERT ON postings TO ledgerline_app;

-- Everything else is mutable: SELECT, INSERT and UPDATE. Nothing is granted DELETE anywhere.
GRANT SELECT, INSERT, UPDATE ON merchants, users, api_keys, accounts, account_balances, holds TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON payment_intents, payment_intent_transitions, processor_attempts TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON refunds, disputes, payouts, payout_schedules TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON fx_quotes, idempotency_keys, outbox_events TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON webhook_endpoints, webhook_deliveries, webhook_attempts TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON recon_runs, recon_breaks, settlement_records TO ledgerline_app;
GRANT SELECT, INSERT, UPDATE ON system_settings, worker_cursors TO ledgerline_app;

GRANT USAGE ON SEQUENCE outbox_events_seq_seq TO ledgerline_app;

GRANT EXECUTE ON FUNCTION ledgerline_balanced_entry_check() TO ledgerline_app;
GRANT EXECUTE ON FUNCTION ledgerline_two_postings_check() TO ledgerline_app;
GRANT EXECUTE ON FUNCTION ledgerline_forbid_mutation() TO ledgerline_app;
