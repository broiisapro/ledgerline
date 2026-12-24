-- A payment the risk check held waits in 'processing' until a person decides. NULL means it was
-- never held, which is true for every existing payment. The read model of the payments list
-- carries the same field, because it has to return the same payment.
ALTER TABLE payment_intents ADD COLUMN review_status text
    CHECK (review_status IN ('pending', 'approved', 'rejected'));

ALTER TABLE rm_payments_list ADD COLUMN review_status text;
