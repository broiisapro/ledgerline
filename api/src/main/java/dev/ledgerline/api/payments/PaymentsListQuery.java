package dev.ledgerline.api.payments;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;

/**
 * The query behind {@code GET /v1/payment_intents}. Declaring another bean of this type replaces the
 * default one, {@link DefaultPaymentsListQuery}.
 */
public interface PaymentsListQuery {

    /**
     * One page of the merchant's intents that match the filter, newest first.
     *
     * @throws IllegalArgumentException when the limit is not between 1 and 100 or the cursor is not
     *         one of the merchant's intents; the API answers it as {@code 400 invalid_request}
     */
    Page<PaymentIntent> list(MerchantId merchant, PaymentIntents.Filter filter, Cursor cursor, int limit);
}
