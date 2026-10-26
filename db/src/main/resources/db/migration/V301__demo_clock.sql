-- The demo clock's restart floor (decision K45). In demo mode the api is the source of truth for
-- the simulated clock, and a restart must not move business time backwards: the offset of the last
-- `/sim-control/clock/advance` (against wall time) and the simulated instant it produced are
-- persisted here and restored at startup. Restoring wall time plus the offset continues the clock
-- in real time; `simulated_at` is the floor, so even a wall clock that jumps backwards can never
-- restore an earlier instant.
--
-- One row, enforced by the primary key and the check. The application role gets exactly the rights
-- the restore/advance path needs; nothing else reads or writes this table.
CREATE TABLE demo_clock (
    id            smallint    PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    simulated_at  timestamptz NOT NULL,
    offset_micros bigint      NOT NULL
);

COMMENT ON TABLE demo_clock IS
    'Demo mode only: the simulated offset and instant a restart restores from (decision K45).';
COMMENT ON COLUMN demo_clock.simulated_at IS
    'The simulated instant at the last clock advance or restore; a restart never goes below it.';
COMMENT ON COLUMN demo_clock.offset_micros IS
    'The simulated clock offset against wall time at that instant, in microseconds.';

GRANT SELECT, INSERT, UPDATE ON demo_clock TO ledgerline_app;
