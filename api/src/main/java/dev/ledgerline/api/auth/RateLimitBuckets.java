package dev.ledgerline.api.auth;

import java.time.Duration;
import java.time.Instant;

/** Where the shared buckets live; an interface so that the limiter can be tested without a database. */
@FunctionalInterface
interface RateLimitBuckets {

    /** {@link TokenBucket#take} on the stored bucket of {@code keyId}, one instance at a time. */
    TokenBucket.Taken take(String keyId, String instance, Instant releasedAt, RateLimit limit, Instant now,
            Duration leaseTime);
}
