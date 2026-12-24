-- Every answer of the risk check, with the rules and the inputs that led to it. A payment can be
-- judged more than once. The payment method itself is never stored, so attempts with one card are
-- counted by its fingerprint: the first 16 hex characters of a SHA-256.
CREATE TABLE risk_decisions (
    id               text PRIMARY KEY,
    merchant_id      text NOT NULL REFERENCES merchants (id),
    intent_id        text NOT NULL REFERENCES payment_intents (id),
    action           text NOT NULL CHECK (action IN ('ALLOW', 'REVIEW', 'BLOCK')),
    score            integer NOT NULL CHECK (score >= 0),
    reasons          jsonb NOT NULL,
    rules_version    text NOT NULL,
    amount_minor     bigint NOT NULL CHECK (amount_minor > 0),
    currency         char(3) NOT NULL CHECK (currency IN ('CAD', 'USD', 'EUR', 'JPY')),
    card_fingerprint text NOT NULL CHECK (card_fingerprint ~ '^[0-9a-f]{16}$'),
    card_country     char(2) NOT NULL,
    ip_country       char(2) NOT NULL,
    -- no default: it comes from the application's clock, which a demo can move
    decided_at       timestamptz NOT NULL
);

CREATE INDEX risk_decisions_card_idx ON risk_decisions (merchant_id, card_fingerprint, decided_at DESC);
CREATE INDEX risk_decisions_intent_idx ON risk_decisions (intent_id, decided_at DESC, id DESC);
CREATE INDEX risk_decisions_merchant_decided_idx ON risk_decisions (merchant_id, decided_at, id);

GRANT SELECT, INSERT ON risk_decisions TO ledgerline_app;
