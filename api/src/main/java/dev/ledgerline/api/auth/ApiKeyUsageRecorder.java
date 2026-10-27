package dev.ledgerline.api.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Records when an API key was last used, at most once per key per minute (issue #185, decision
 * K57).
 *
 * <p>Every {@code /v1} request authenticates, and the authentication used to commit a
 * {@code last_used_at} update unconditionally. That was one of the four Hikari acquisitions a
 * transfer took — the key lookup, this update, the idempotency claim and the business transaction —
 * and the update buys nothing per request: the dashboard shows {@code last_used_at} as a timestamp
 * and the contract promises nothing fresher than that. The gate therefore performs the update on
 * the first use of each minute per key and leaves the rest of the minute's requests with the key
 * lookup only.
 *
 * <p>The gate is a per-key compare-and-set on an in-memory map: concurrent requests for the same
 * key agree on exactly one writer instead of racing into several updates. It is per instance, so
 * the worst case in a horizontally scaled deployment is one write per key per instance per minute —
 * never more than the old code, and independent of request volume.
 *
 * <p>The write runs in {@link ApiKeyLastUsedWriter}'s own {@code REQUIRES_NEW} transaction so it can
 * never join the request's business transaction, and it can never fail the request: a failed write
 * is logged without the secret and swallowed. The attempt still counts against the gate, so a
 * database that is refusing writes is retried once a minute rather than once per request.
 */
@Component
public class ApiKeyUsageRecorder {

    /** The longest {@code last_used_at} may lag behind a request's own time. */
    static final Duration MIN_WRITE_INTERVAL = Duration.ofMinutes(1);

    /**
     * Pruning starts only above this many tracked keys, so the common case stays one map read per
     * request. A busy instance with many keys drops the entries that no longer suppress anything,
     * which bounds the map by the keys active in the last minute plus the current burst.
     */
    private static final int PRUNE_THRESHOLD = 1_024;

    private static final Logger log = LoggerFactory.getLogger(ApiKeyUsageRecorder.class);

    private final Clock clock;
    private final ApiKeyLastUsedWriter writer;
    private final Map<String, Instant> lastWrite = new ConcurrentHashMap<>();

    public ApiKeyUsageRecorder(Clock clock, ApiKeyLastUsedWriter writer) {
        this.clock = clock;
        this.writer = writer;
    }

    /** Records the use unless this key's previous write is less than a minute old; never throws. */
    void recordUse(String keyId) {
        Instant now = clock.instant();
        if (!claimMinute(keyId, now)) {
            return;
        }

        try {
            writer.record(keyId, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        } catch (RuntimeException failure) {
            // The request already authenticated successfully; losing the timestamp is not an error.
            log.warn("could not record API key usage; the request is unaffected", failure);
        }
        prune(now);
    }

    /**
     * The atomic per-key decision: exactly one caller observes a stale (or absent) entry, stamps it
     * with {@code now} and wins the write. {@link ConcurrentHashMap#compute} runs the function under
     * the bin lock, so no two callers can both see the old value.
     */
    private boolean claimMinute(String keyId, Instant now) {
        AtomicBoolean claimed = new AtomicBoolean();
        lastWrite.compute(keyId, (id, previous) -> {
            if (previous == null || !now.isBefore(previous.plus(MIN_WRITE_INTERVAL))) {
                claimed.set(true);
                return now;
            }
            return previous;
        });
        return claimed.get();
    }

    /** Drops entries older than the interval: they carry no information because their next use writes. */
    private void prune(Instant now) {
        if (lastWrite.size() <= PRUNE_THRESHOLD) {
            return;
        }
        Instant staleBefore = now.minus(MIN_WRITE_INTERVAL);
        lastWrite.entrySet().removeIf(entry -> entry.getValue().isBefore(staleBefore));
    }
}
