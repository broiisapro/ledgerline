-- From now on abc and "abc" are the same idempotency key, stored without the quotes. Stored keys
-- must follow, or a client that repeats a quoted request would have it carried out a second time.
-- Where both forms exist, they belong to two different requests and stay as they are.
UPDATE idempotency_keys AS quoted
SET key = substr(quoted.key, 2, length(quoted.key) - 2)
WHERE quoted.key ~ '^"([A-Za-z0-9._:-]+|[A-Za-z*][A-Za-z0-9!#$%&''*+.^_`|~:-]*)"$'
  AND NOT EXISTS (
      SELECT 1
      FROM idempotency_keys AS bare
      WHERE bare.merchant_id = quoted.merchant_id
        AND bare.key = substr(quoted.key, 2, length(quoted.key) - 2));
