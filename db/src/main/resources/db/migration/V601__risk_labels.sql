-- What a simulated payment really was, so a backtest can compare it with what the rules decided.
CREATE TABLE risk_labels (
    intent_id  text PRIMARY KEY REFERENCES payment_intents (id),
    label      text NOT NULL
               CHECK (label IN ('normal', 'card_testing', 'outsized_amount', 'country_mismatch', 'refund_abuse')),
    created_at timestamptz NOT NULL
);

GRANT SELECT, INSERT ON risk_labels TO ledgerline_app;
