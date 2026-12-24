package dev.ledgerline.api.rails;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs {@link MoneyRequestRail#followUp} on a fixed delay. */
@Component
@ConditionalOnProperty(prefix = "ledgerline.rail.worker", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class MoneyRequestWorker {

    private static final Logger LOG = LoggerFactory.getLogger(MoneyRequestWorker.class);

    private final MoneyRequestRail rail;

    public MoneyRequestWorker(MoneyRequestRail rail) {
        this.rail = rail;
    }

    @Scheduled(fixedDelayString = "${ledgerline.rail.worker.poll-interval-ms:1000}")
    public void poll() {
        try {
            int resolved = rail.followUp();
            if (resolved > 0) {
                LOG.info("{} money request(s) reached a final status", resolved);
            }
        } catch (RuntimeException failure) {
            LOG.warn("the money request pass failed; the next one tries again", failure);
        }
    }
}
