-- Requests per second this key may send on average; NULL means the default of the application.
ALTER TABLE api_keys ADD COLUMN rate_limit_per_second integer
    CHECK (rate_limit_per_second BETWEEN 1 AND 1000000);

-- One token bucket per API key, shared by every instance of the API. An instance takes a few tokens
-- at a time and spends them from memory, so most requests need no write here.
CREATE TABLE api_key_rate_buckets (
    key_id       text PRIMARY KEY REFERENCES api_keys (id),
    -- millionths of a token: at n requests a second, exactly n of them arrive every microsecond
    tokens_micro bigint NOT NULL CHECK (tokens_micro >= 0),
    refilled_at  timestamptz NOT NULL,
    -- the tokens each instance holds, by instance: they still count as part of the bucket when it is
    -- refilled, otherwise a full bucket plus the tokens already handed out would exceed the limit
    leases       jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(leases) = 'object')
);

GRANT SELECT, INSERT, UPDATE ON api_key_rate_buckets TO ledgerline_app;
