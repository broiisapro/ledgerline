-- Reconciliation bookkeeping for idempotent re-runs (Epic 05, FR-1.24). A settlement file has no
-- natural row key (the same processor_ref may legitimately appear twice, which is itself the
-- DUPLICATE break), so each imported row gets the position it occupied in the file: unique per run,
-- which is what makes re-running a date import each row exactly once. recon_breaks gains the record
-- it classified, so one record can be classified exactly once by a unique index instead of by
-- convention.

ALTER TABLE settlement_records ADD COLUMN record_no integer
    CHECK (record_no IS NULL OR record_no >= 0);

CREATE UNIQUE INDEX settlement_records_run_record_no_idx
    ON settlement_records (run_id, record_no)
    WHERE run_id IS NOT NULL AND record_no IS NOT NULL;

ALTER TABLE recon_breaks ADD COLUMN record_id text REFERENCES settlement_records (id);

-- MISSING_IN_SETTLEMENT breaks have no settlement record (the ledger item has no row in the file),
-- so the unique index is partial.
CREATE UNIQUE INDEX recon_breaks_record_idx ON recon_breaks (record_id)
    WHERE record_id IS NOT NULL;
