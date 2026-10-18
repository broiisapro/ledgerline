package dev.ledgerline.api.auth;

import java.time.OffsetDateTime;

/**
 * The contract's {@code Session} response: the signed-in user and its merchant
 * ({@code POST /auth/login}, {@code GET /auth/me}). Field names render snake_case like the rest of
 * the API.
 */
public record SessionResponse(UserView user, MerchantView merchant) {

    public record UserView(String id, String email, String name, String role, OffsetDateTime createdAt) {
    }

    public record MerchantView(String id, String name, int feeBps, long fixedFeeMinor, String defaultApiVersion,
            OffsetDateTime createdAt) {
    }
}
