-- The card file and the rail file of one day are reconciled in runs of their own. V580 added the
-- rule that allows one run per date and type; the older rule allowed only one per date.
ALTER TABLE recon_runs DROP CONSTRAINT recon_runs_settlement_date_key;
