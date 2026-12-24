-- What happened to a payment, in order: replaying a payment's events gives its payment_intents row.
--
-- The unique key is also the concurrency control. Two writers that read the same last event both
-- try to add the next number, and the second one fails.
CREATE TABLE payment_intent_events (
    id          text PRIMARY KEY,
    intent_id   text NOT NULL REFERENCES payment_intents (id),
    seq         bigint NOT NULL CHECK (seq > 0),
    -- a row can never be corrected, so a type nothing can replay must not get in
    type        text NOT NULL
                CHECK (type IN ('created', 'confirmed', 'canceled', 'held_for_review', 'review_approved',
                                'review_rejected', 'blocked', 'charge_approved', 'charge_declined',
                                'charge_unknown', 'refund_reserved', 'refund_succeeded', 'refund_released',
                                'dispute_opened', 'dispute_won', 'dispute_lost', 'settled', 'imported')),
    payload     jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    -- no default: it comes from the application's clock, which a demo can move
    occurred_at timestamptz NOT NULL,
    UNIQUE (intent_id, seq)
);

-- Append-only like the journal, and by the same function: its message names the journal, its detail
-- names this table.
CREATE TRIGGER forbid_mutation
    BEFORE UPDATE OR DELETE ON payment_intent_events
    FOR EACH ROW
    EXECUTE FUNCTION ledgerline_forbid_mutation();

CREATE TRIGGER forbid_mutation_truncate
    BEFORE TRUNCATE ON payment_intent_events
    FOR EACH STATEMENT
    EXECUTE FUNCTION ledgerline_forbid_mutation();

GRANT SELECT, INSERT ON payment_intent_events TO ledgerline_app;
