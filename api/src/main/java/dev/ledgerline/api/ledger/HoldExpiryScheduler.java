package dev.ledgerline.api.ledger;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Releases expired holds (FR-1.5) within the contract's 60-second window. The scheduler only wakes
 * the work up; {@link LedgerHolds#releaseExpired(int)} owns the transaction and the
 * {@code FOR UPDATE SKIP LOCKED} claim, so several instances (or overlapping runs) cooperate and
 * a hold is released exactly once.
 *
 * <p>Time comes from the injected {@link java.time.Clock}, so the demo clock and the tests can move
 * expiry without waiting. A failing run logs and waits for the next tick: the next poll retries the
 * same expired holds, because nothing was committed.
 */
@Component
@ConditionalOnProperty(name = "ledgerline.ledger.holds.expiry.enabled", havingValue = "true", matchIfMissing = true)
public class HoldExpiryScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(HoldExpiryScheduler.class);

    private final LedgerHolds holds;
    private final int batchSize;

    public HoldExpiryScheduler(LedgerHolds holds,
            @Value("${ledgerline.ledger.holds.expiry.batch-size:50}") int batchSize) {
        this.holds = holds;
        this.batchSize = batchSize;
    }

    /** One poll: release a bounded batch of expired holds. */
    @Scheduled(fixedDelayString = "${ledgerline.ledger.holds.expiry.poll-interval-ms:2000}")
    public void releaseExpiredHolds() {
        try {
            int released = holds.releaseExpired(batchSize);
            if (released > 0) {
                LOG.info("released {} expired hold(s)", released);
            }
        } catch (RuntimeException failure) {
            LOG.warn("expired-hold release failed; the next poll retries (within {})", Duration.ofSeconds(60), failure);
        }
    }
}
