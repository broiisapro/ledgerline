-- Dashboard identity (FR-1.22): the contract's User schema carries a display name and a role, and
-- API keys carry the dashboard-visible name they were created with. Defaults keep the migration
-- safe on a populated database; application code always writes both values explicitly.

ALTER TABLE users ADD COLUMN name text NOT NULL DEFAULT '';
ALTER TABLE users ADD COLUMN role text NOT NULL DEFAULT 'owner' CHECK (role IN ('owner', 'member'));
ALTER TABLE api_keys ADD COLUMN name text NOT NULL DEFAULT 'API key';
-- roll replaces the secret in place and records when it happened (FR-1.22)
ALTER TABLE api_keys ADD COLUMN rolled_at timestamptz;
