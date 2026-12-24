package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;

import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.core.PaymentIntentStateMachine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Unknown outcomes are resolved, never guessed. The worker claims attempts with
 * {@code outcome='unknown'} whose {@code next_lookup_at} is due — and stale {@code pending}
 * attempts, the ones a crash between the processor call and tx2 left behind — with
 * {@code FOR UPDATE SKIP LOCKED}; the claim extends {@code next_lookup_at} by the capped
 * exponential backoff (1 s, 2 s, 4 s … 60 s, on the injected clock), so cooperating instances never
 * race on the same attempt. Each claim then calls {@code ProcessorClient.lookup(key)} outside any
 * transaction and completes the intent from the processor's answer in one transaction, through the
 * same code path the confirm flow uses. It never charges again and never mints a new key.
 *
 * <p>Completion is exactly-once even if a live confirm request is still finishing when the worker
 * resolves the attempt: the first completion claims {@code completed_at}, the loser posts nothing.
 */
@Component
public class PaymentRecovery {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentRecovery.class);

    /**
     * A {@code pending} attempt is only recoverable after this grace: a live request between tx1 and
     * tx2 may still be in flight (the processor read timeout is 10 s), and the worker must not race
     * it before it is genuinely dead. The exactly-once claim makes even that race harmless, but the
     * grace keeps normal traffic out of the queue.
     */
    public static final Duration PENDING_GRACE = Duration.ofSeconds(30);

    private final DSLContext dsl;
    private final Clock clock;
    private final ProcessorClient processor;
    private final PaymentIntents intents;
    private final PaymentConfirmations confirmations;
    private final MerchantLedgers ledgers;
    private final PaymentsProperties properties;

    public PaymentRecovery(DSLContext dsl, Clock clock, ProcessorClient processor, PaymentIntents intents,
            PaymentConfirmations confirmations, MerchantLedgers ledgers, PaymentsProperties properties) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.processor = Objects.requireNonNull(processor, "processor");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.confirmations = Objects.requireNonNull(confirmations, "confirmations");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    /**
     * One recovery pass: claim due attempts, look each up, complete the resolvable ones. One that
     * keeps losing to concurrent transactions is left for a later pass and doesn't stop the others.
     *
     * @return the number of attempts resolved to a terminal outcome
     */
    public int recoverDue() {
        List<Claimed> due = ledgers.inRetryingTransaction(this::claimDue);
        int resolved = 0;
        for (Claimed claimed : due) {
            Optional<ProcessorClient.ChargeStatus> status = processor.lookup(claimed.processorKey());
            if (status.isEmpty()) {
                continue;
            }
            ProcessorClient.ChargeStatus found = status.get();
            if (found.outcome() != ProcessorClient.ProcessorOutcome.APPROVED
                    && found.outcome() != ProcessorClient.ProcessorOutcome.DECLINED) {
                continue;
            }
            try {
                PaymentIntent intent = ledgers.inRetryingTransaction(
                        () -> confirmations.resolve(claimed.completion(), found));
                if (intent != null) {
                    resolved++;
                }
            } catch (ConcurrencyConflictException conflict) {
                LOG.warn("could not complete payment {} from the processor's answer; a later pass retries",
                        claimed.completion().intentId(), conflict);
            }
        }
        return resolved;
    }

    private List<Claimed> claimDue() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime dueNow = offsetDateTime(now);
        OffsetDateTime pendingCutoff = offsetDateTime(now.minus(PENDING_GRACE));
        Condition due = PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("payment_intent")
                .and(PROCESSOR_ATTEMPTS.KIND.eq("charge"))
                .and(PROCESSOR_ATTEMPTS.COMPLETED_AT.isNull())
                .and(PROCESSOR_ATTEMPTS.OUTCOME.eq("unknown")
                        .and(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT.isNotNull())
                        .and(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT.le(dueNow))
                        .or(PROCESSOR_ATTEMPTS.OUTCOME.eq("pending")
                                .and(PROCESSOR_ATTEMPTS.CREATED_AT.le(pendingCutoff))
                                .and(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT.isNull()
                                        .or(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT.le(dueNow)))));
        List<Record> rows = dsl.selectFrom(PROCESSOR_ATTEMPTS)
                .where(due)
                .orderBy(PROCESSOR_ATTEMPTS.CREATED_AT.asc())
                .limit(properties.recovery().batchSize())
                .forUpdate()
                .skipLocked()
                .fetch();
        List<Claimed> claimed = new ArrayList<>(rows.size());
        for (Record row : rows) {
            int lookupAttempts = row.get(PROCESSOR_ATTEMPTS.LOOKUP_ATTEMPTS) + 1;
            dsl.update(PROCESSOR_ATTEMPTS)
                    .set(PROCESSOR_ATTEMPTS.LOOKUP_ATTEMPTS, lookupAttempts)
                    .set(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT,
                            offsetDateTime(now.plus(backoff(properties.recovery(), lookupAttempts))))
                    .where(PROCESSOR_ATTEMPTS.ID.eq(row.get(PROCESSOR_ATTEMPTS.ID)))
                    .execute();
            PaymentIntent intent = intents.requireForRecovery(row.get(PROCESSOR_ATTEMPTS.OBJECT_ID));
            claimed.add(new Claimed(new PaymentConfirmations.ChargeCompletion(intent.id(), intent.merchantId(),
                    intent.amountMinor(), intent.currency(), row.get(PROCESSOR_ATTEMPTS.ID)),
                    row.get(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY), lookupAttempts));
        }
        return claimed;
    }

    /**
     * The retry schedule on the injected clock: {@code initial * 2^(n-1)}, capped. With the
     * defaults that is 1 s, 2 s, 4 s, 8 s, 16 s, 32 s, 60 s, 60 s …
     */
    public static Duration backoff(PaymentsProperties.Recovery recovery, int lookupAttempts) {
        long wait = recovery.initialBackoffMs();
        for (int attempt = 1; attempt < lookupAttempts && wait < recovery.maxBackoffMs(); attempt++) {
            wait = Math.min(wait * 2, recovery.maxBackoffMs());
        }
        return Duration.ofMillis(wait);
    }

    private static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** One claimed attempt and where to complete it. */
    private record Claimed(PaymentConfirmations.ChargeCompletion completion, String processorKey,
                           int lookupAttempts) {
    }
}
