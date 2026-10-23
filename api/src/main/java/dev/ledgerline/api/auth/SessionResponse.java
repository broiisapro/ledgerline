package dev.ledgerline.api.auth;

import java.time.OffsetDateTime;

/**
 * The contract's {@code Session} response: the signed-in user, its merchant, the CSRF token a
 * dashboard session must send in {@code X-CSRF-Token} on mutating requests, and whether the API
 * runs in demo mode (decisions K26). Field names render snake_case like the rest of the API.
 */
public record SessionResponse(UserView user, MerchantView merchant, String csrfToken, boolean demoMode) {

    public record UserView(String id, String email, String name, String role, OffsetDateTime createdAt) {
    }

    public record MerchantView(String id, String name, int feeBps, long fixedFeeMinor, String defaultApiVersion,
            OffsetDateTime createdAt) {
    }
}
