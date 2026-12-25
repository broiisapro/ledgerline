package dev.ledgerline.api.recon;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The daily reconciliation of FR-1.24: once the injected clock's UTC time has passed 06:00, the
 * previous UTC business date is reconciled, for the card processor and for the bank rail. Time comes from the {@link Clock} bean, so the demo
 * clock and the tests move the due moment without waiting, and {@link #runDue()} is a plain method
 * a test can call directly.
 *
 * <p>The due check runs on a fixed delay; {@code lastRun} remembers the most recent date this
 * instance triggered for each of them, so each simulated day reconciles once. A failed run leaves the reference
 * unchanged and the next poll retries, and because a run is idempotent per date, an overlapping
 * instance or a retry can never post twice. The scheduler only wakes the work up:
 * {@link ReconciliationService#run(LocalDate)} owns the fetch and the transaction.
 */
@Component
@ConditionalOnProperty(name = "ledgerline.recon.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class ReconciliationScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(ReconciliationScheduler.class);
    private static final LocalTime DAILY_AT = LocalTime.of(6, 0);

    private final ReconciliationService reconciliation;
    private final Clock clock;
    private final Map<ReconRunType, LocalDate> lastRun = new ConcurrentHashMap<>();

    public ReconciliationScheduler(ReconciliationService reconciliation, Clock clock) {
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** One poll: reconcile the previous UTC business date when the simulated clock says it is due. */
    @Scheduled(fixedDelayString = "${ledgerline.recon.scheduler.poll-interval-ms:30000}")
    public void runDue() {
        LocalDate businessDate = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (clock.instant().atZone(ZoneOffset.UTC).toLocalTime().isBefore(DAILY_AT)) {
            return;
        }
        LocalDate due = businessDate.minusDays(1);
        for (ReconRunType type : ReconRunType.values()) {
            runOnce(type, due);
        }
    }

    /** A file that can't be reconciled doesn't hold up the other one. */
    private void runOnce(ReconRunType type, LocalDate due) {
        LocalDate previous = lastRun.get(type);
        if (previous != null && !previous.isBefore(due)) {
            return;
        }
        try {
            ReconRun run = reconciliation.run(type, due);
            lastRun.put(type, due);
            LOG.info("scheduled {} reconciliation of {} completed with {} break(s)", type.wireName(), due,
                    run.breaksCount());
        } catch (RuntimeException failure) {
            LOG.warn("scheduled {} reconciliation of {} failed; the next poll retries", type.wireName(), due, failure);
        }
    }
}
