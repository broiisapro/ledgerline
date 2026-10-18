-- The frozen IdempotencyStore.claim(merchant, key, fingerprint, lease) signature carries the method
-- and path inside the SHA-256 fingerprint, so the store has nothing to put into the two descriptive
-- columns the baseline declared NOT NULL. They stay available for operators and future debugging,
-- but a claim may leave them unset.
ALTER TABLE idempotency_keys ALTER COLUMN request_method DROP NOT NULL;
ALTER TABLE idempotency_keys ALTER COLUMN request_path DROP NOT NULL;
