-- The contract's Refund carries failure_code; a refund the processor declines needs to say why.
-- Additive and forward-only (decision A8); the application role already holds UPDATE on refunds,
-- which covers a column added later. Regenerate jOOQ in the same PR (decision K19).
ALTER TABLE refunds ADD COLUMN failure_code text;
