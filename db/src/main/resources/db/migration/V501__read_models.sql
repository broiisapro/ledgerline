-- Read models: copies built from the event stream, which can be emptied and built again at any
-- time. That is why the application role may delete from them, unlike from any source table, and
-- why they have no foreign keys: events of different topics arrive in no particular order.

-- The fields GET /v1/payment_intents returns, filters and sorts by.
CREATE TABLE rm_payments_list (
    id                    text PRIMARY KEY,
    merchant_id           text NOT NULL,
    amount_minor          bigint NOT NULL CHECK (amount_minor > 0),
    currency              char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    description           text NOT NULL DEFAULT '',
    state                 text NOT NULL,
    failure_code          text,
    pm_brand              text,
    pm_last4              char(4),
    pm_exp_month          integer,
    pm_exp_year           integer,
    processor_ref         text,
    amount_refunded_minor bigint NOT NULL DEFAULT 0 CHECK (amount_refunded_minor >= 0),
    refund_count          integer NOT NULL DEFAULT 0 CHECK (refund_count >= 0),
    metadata              jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at            timestamptz NOT NULL,
    updated_at            timestamptz NOT NULL
);

CREATE INDEX rm_payments_list_merchant_created_idx ON rm_payments_list (merchant_id, created_at DESC, id DESC);

-- One row per merchant, UTC day and currency.
CREATE TABLE rm_merchant_daily_summary (
    merchant_id    text NOT NULL,
    summary_date   date NOT NULL,
    currency       char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    gross_minor    bigint NOT NULL DEFAULT 0 CHECK (gross_minor >= 0),
    fees_minor     bigint NOT NULL DEFAULT 0 CHECK (fees_minor >= 0),
    refunds_minor  bigint NOT NULL DEFAULT 0 CHECK (refunds_minor >= 0),
    net_minor      bigint NOT NULL DEFAULT 0,
    payments_count integer NOT NULL DEFAULT 0 CHECK (payments_count >= 0),
    refunds_count  integer NOT NULL DEFAULT 0 CHECK (refunds_count >= 0),
    updated_at     timestamptz NOT NULL,
    PRIMARY KEY (merchant_id, summary_date, currency),
    CHECK (net_minor = gross_minor - fees_minor - refunds_minor)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON rm_payments_list, rm_merchant_daily_summary TO ledgerline_app;
