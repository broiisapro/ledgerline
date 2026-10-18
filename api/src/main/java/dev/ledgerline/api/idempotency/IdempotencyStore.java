package dev.ledgerline.api.idempotency;

import dev.ledgerline.api.common.MerchantId;
import java.time.Duration;

/**
 * Claims and completes idempotency keys (FR-1.18, decision K3). Frozen for Phase 1.
 *
 * <p>{@link #claim} runs in its own short transaction with a lease, and {@link #complete} is called
 * inside the business transaction, so a crash can never leave an effect without its stored response.
 */
public interface IdempotencyStore {

    Claim claim(MerchantId merchant, String key, String fingerprint, Duration lease);

    void complete(MerchantId merchant, String key, StoredResponse response);

    /**
     * Releases a claim whose response must not be stored (a status of 500 or above, decision K12):
     * the lease is cleared, so the key is claimable again at once instead of after the lease
     * expires. Releasing an unknown or already completed key is a no-op.
     */
    void release(MerchantId merchant, String key);
}
