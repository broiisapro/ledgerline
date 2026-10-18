-- Ledger engine V100: the timestamps a hold's terminal state happened at.
--
-- The contract's Hold carries released_at and captured_at, and the original V1 holds table only
-- had updated_at. Two nullable timestamptz columns are the honest shape: a released or expired
-- hold gets released_at, a captured hold gets captured_at, and an active hold has neither.
--
-- Forward-only (decision A8); the app role's UPDATE grant on holds already covers the columns.

ALTER TABLE holds ADD COLUMN released_at timestamptz;
ALTER TABLE holds ADD COLUMN captured_at timestamptz;
