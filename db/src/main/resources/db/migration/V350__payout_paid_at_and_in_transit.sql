-- Payouts (FR-1.16, decision K24): a payout submitted to the bank rail is in_transit until the
-- rail's event resolves it to paid or failed; the contract's Payout also carries paid_at.
ALTER TABLE payouts ADD COLUMN paid_at timestamptz;

ALTER TABLE payouts DROP CONSTRAINT payouts_status_check;
ALTER TABLE payouts ADD CONSTRAINT payouts_status_check
    CHECK (status IN ('pending', 'in_transit', 'paid', 'failed'));
