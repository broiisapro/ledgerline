package dev.ledgerline.api.payments;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link PaymentRecovery} on a fixed delay. The recovery itself is a plain bean, so
 * integration tests run passes by hand with the worker switched off
 * ({@code ledgerline.payments.recovery.enabled=false}, the {@code PostgresIT} default) and no test
 * ever waits on a poll.
 */
@Component
@ConditionalOnProperty(prefix = "ledgerline.payments.recovery", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class PaymentRecoveryWorker {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentRecoveryWorker.class);

    private final PaymentRecovery recovery;

    public PaymentRecoveryWorker(PaymentRecovery recovery) {
        this.recovery = recovery;
    }

    @Scheduled(fixedDelayString = "${ledgerline.payments.recovery.poll-interval-ms:1000}")
    public void poll() {
        try {
            int resolved = recovery.recoverDue();
            if (resolved > 0) {
                LOG.info("recovery resolved {} unknown processor outcome(s)", resolved);
            }
        } catch (RuntimeException failure) {
            // a failed pass is retried on the next tick; every completion is transactional
            LOG.warn("the processor-outcome recovery pass failed and will be retried", failure);
        }
    }
}
