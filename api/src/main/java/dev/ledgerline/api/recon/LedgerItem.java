package dev.ledgerline.api.recon;

import dev.ledgerline.core.CurrencyCode;

/**
 * The ledger side of one settlement record's business date (FR-1.24): an approved charge attempt, a
 * succeeded refund, a paid payout, an opened dispute or a won dispute reversal. {@code grossMinor}
 * is always the positive ledger amount; the settlement record's signed amount is compared against
 * it with the record type's documented sign.
 *
 * @param objectType one of {@code payment_intent}, {@code refund}, {@code payout}, {@code dispute},
 *     {@code dispute_reversal}, {@code money_request}
 * @param platformFeeMinor the merchant_balance / fee_revenue split of a charge capture (FR-1.12);
 *     zero for every other object type
 * @param settled whether the item already has its settlement recorded, which makes a second record
 *     for it a DUPLICATE
 */
record LedgerItem(String objectType, String objectId, String merchantId, String processorRef,
                  CurrencyCode currency, long grossMinor, long platformFeeMinor, String entryId,
                  boolean settled) {

    /** The key that identifies this item when matching records to the ledger. */
    String key() {
        return objectType + ":" + objectId;
    }
}
