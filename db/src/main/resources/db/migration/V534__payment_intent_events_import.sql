-- Gives every existing payment events that replay to exactly its current row.
--
-- 'created' is real history: a payment's merchant, amount, currency, description and metadata never
-- change after the insert, and created_at says when that was.
--
-- What came after can't be told from the tables. Nothing recorded when a refund was reserved or
-- released, when an answer was lost, when a review was decided or how often the row's version moved.
-- So a payment that has changed since gets one 'imported' event with the state it is in, dated by
-- the row's last update. payment_intent_transitions keeps the status changes that are known.
--
-- open_refunds lists the refunds still waiting for the processor. Their amounts are already part of
-- amount_refunded_minor, and only the refund that reserved an amount may give it back.
--
-- One statement, so that both events of a payment are read from the same snapshot.
WITH payments AS (
    SELECT p.*,
           jsonb_strip_nulls(jsonb_build_object(
               'status', p.status,
               'pm_brand', p.pm_brand,
               'pm_last4', p.pm_last4,
               'pm_exp_month', p.pm_exp_month,
               'pm_exp_year', p.pm_exp_year,
               'failure_code', p.failure_code,
               'review_status', p.review_status,
               'processor_outcome', p.processor_outcome,
               'fee_minor', p.fee_minor,
               'amount_captured_minor', p.amount_captured_minor,
               'amount_refunded_minor', p.amount_refunded_minor,
               'status_before_dispute', p.status_before_dispute,
               'capture_entry_id', p.capture_entry_id,
               'settlement_entry_id', p.settlement_entry_id,
               'version', p.version,
               'open_refunds', r.open_refunds)) AS progress
      FROM payment_intents p
      LEFT JOIN (SELECT payment_intent_id, jsonb_object_agg(id, amount_minor) AS open_refunds
                   FROM refunds
                  WHERE status = 'pending'
                  GROUP BY payment_intent_id) r ON r.payment_intent_id = p.id
), events AS (
    SELECT id AS intent_id, 1 AS seq, 'created' AS type, created_at AS occurred_at,
           jsonb_build_object(
               'merchant_id', merchant_id,
               'amount_minor', amount_minor,
               'currency', currency,
               'description', description,
               'metadata', metadata) AS payload
      FROM payments
    UNION ALL
    SELECT id, 2, 'imported', updated_at, progress
      FROM payments
        -- a payment nobody has touched is complete with 'created'
     WHERE updated_at <> created_at
        OR progress <> '{"status": "requires_payment_method", "version": 0,
                         "amount_captured_minor": 0, "amount_refunded_minor": 0}'
)
INSERT INTO payment_intent_events (id, intent_id, seq, type, payload, occurred_at)
SELECT 'pie_' || left(replace(gen_random_uuid()::text, '-', ''), 26), intent_id, seq, type, payload, occurred_at
  FROM events;
