-- A replaced signing secret stays valid until expires_at, so a receiver can switch to the new one
-- without missing a delivery. The current secret stays in webhook_endpoints.secret_enc.
CREATE TABLE webhook_endpoint_secrets (
    endpoint_id       text NOT NULL REFERENCES webhook_endpoints (id),
    secret_ciphertext bytea NOT NULL,
    created_at        timestamptz NOT NULL,
    expires_at        timestamptz NOT NULL,
    CHECK (expires_at > created_at)
);

CREATE INDEX webhook_endpoint_secrets_endpoint_idx ON webhook_endpoint_secrets (endpoint_id, expires_at);

-- DELETE: an expired secret is removed instead of being kept
GRANT SELECT, INSERT, DELETE ON webhook_endpoint_secrets TO ledgerline_app;
