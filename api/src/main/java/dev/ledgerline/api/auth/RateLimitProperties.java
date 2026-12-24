package dev.ledgerline.api.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The request limit of an API key without a limit of its own ({@code ledgerline.ratelimit.*}):
 * requests a second on average, and the largest burst. A key's own rate keeps the same proportion
 * between the two.
 */
@ConfigurationProperties("ledgerline.ratelimit")
record RateLimitProperties(int perSecond, int burst) {

    RateLimit limit() {
        return new RateLimit(perSecond, burst);
    }
}
