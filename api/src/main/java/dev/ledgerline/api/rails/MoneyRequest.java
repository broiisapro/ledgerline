package dev.ledgerline.api.rails;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A merchant's request for money over the bank rail.
 *
 * @param railRef the rail's reference, empty until the rail has answered
 * @param entryId the pending entry an accepted request posted
 * @param postedEntryId the entry that settled it
 * @param resolvedAt when the request reached its final status, on the rail's clock
 */
public record MoneyRequest(String id, MerchantId merchantId, String payerHandle, long amountMinor,
                           CurrencyCode currency, Optional<String> memo, MoneyRequestStatus status,
                           Optional<String> declineCode, Optional<String> railRef, Optional<String> entryId,
                           Optional<String> postedEntryId, Instant expiresAt, Optional<Instant> resolvedAt,
                           Instant createdAt, Instant updatedAt) {

    /** The rail's idempotency key: always the same for a request, so sending it again is safe. */
    String railKey() {
        return id + ":attempt_1";
    }

    /** The contract's {@code MoneyRequest}, used for responses and for events alike. */
    public Map<String, Object> representation() {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("id", id);
        object.put("merchant_id", merchantId.value());
        object.put("payer_handle", payerHandle);
        object.put("amount_minor", amountMinor);
        object.put("currency", currency.name());
        memo.ifPresent(value -> object.put("memo", value));
        object.put("status", status.wireName());
        declineCode.ifPresent(value -> object.put("decline_code", value));
        railRef.ifPresent(value -> object.put("rail_ref", value));
        entryId.ifPresent(value -> object.put("entry_id", value));
        postedEntryId.ifPresent(value -> object.put("posted_entry_id", value));
        object.put("expires_at", expiresAt.toString());
        resolvedAt.ifPresent(value -> object.put("resolved_at", value.toString()));
        object.put("created_at", createdAt.toString());
        object.put("updated_at", updatedAt.toString());
        return object;
    }
}
