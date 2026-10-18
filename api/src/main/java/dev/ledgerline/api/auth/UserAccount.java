package dev.ledgerline.api.auth;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;

/**
 * One user row plus the merchant it belongs to, for the dashboard session endpoints (FR-1.22).
 *
 * <p>{@code passwordHash} is Argon2id and never leaves this package except into
 * {@code PasswordEncoder.matches}; no response type carries it.
 */
public record UserAccount(String id, MerchantId merchantId, String email, String name, String role,
        String passwordHash, java.time.OffsetDateTime createdAt) {

    /** The merchant fields the {@code Session} schema publishes. */
    public record MerchantAccount(MerchantId id, String name, int feeBps, long fixedFeeMinor,
            ApiVersion defaultApiVersion, java.time.OffsetDateTime createdAt) {
    }
}
