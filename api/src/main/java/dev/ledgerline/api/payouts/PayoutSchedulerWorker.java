package dev.ledgerline.api.payouts;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives the daily payout run and the submission recovery on a fixed delay (FR-1.16): one tick runs
 * {@link PayoutScheduler#runDue()} and then re-drives any payout that was created but never
 * submitted ({@link Payouts#submitPending(int)}), which is what recovers a process that died between
 * the creation transaction and the bank rail call. The beans themselves are plain, so tests and the
 * demo drive them directly.
 */
@Component
@ConditionalOnProperty(prefix = "ledgerline.payouts.scheduler", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class PayoutSchedulerWorker {

    private static final Logger LOG = LoggerFactory.getLogger(PayoutSchedulerWorker.class);

    private final PayoutScheduler scheduler;
    private final Payouts payouts;
    private final int recoveryBatchSize;

    public PayoutSchedulerWorker(PayoutScheduler scheduler, Payouts payouts,
            @Value("${ledgerline.payouts.scheduler.recovery-batch-size:10}") int recoveryBatchSize) {
        this.scheduler = scheduler;
        this.payouts = payouts;
        this.recoveryBatchSize = recoveryBatchSize;
    }

    /** One tick: due daily runs, then the pending-submission recovery pass. */
    @Scheduled(fixedDelayString = "${ledgerline.payouts.scheduler.poll-interval-ms:5000}")
    public void poll() {
        try {
            int created = scheduler.runDue();
            if (created > 0) {
                LOG.info("the daily payout run created {} payout(s)", created);
            }
            int recovered = payouts.submitPending(recoveryBatchSize);
            if (recovered > 0) {
                LOG.info("submitted {} payout(s) that were waiting for the bank rail", recovered);
            }
        } catch (RuntimeException failure) {
            LOG.warn("the payout scheduler tick failed; the next tick retries", failure);
        }
    }
}
