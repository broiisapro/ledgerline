package dev.ledgerline.api.processor.events;

import static dev.ledgerline.db.jooq.Tables.PAYOUTS;

import dev.ledgerline.api.ledger.Hold;
import dev.ledgerline.api.ledger.HoldId;
import dev.ledgerline.api.ledger.HoldState;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.LedgerHolds;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.payouts.Payout;
import dev.ledgerline.api.payouts.PayoutStatus;
import dev.ledgerline.api.payouts.Payouts;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves payouts from the processor feed (FR-1.16, decision K24) — the bank rail's
 * {@code payout.paid|failed} event is the only source of a payout's terminal state:
 *
 * <ul>
 *   <li>{@code paid}: the payout's money leaves the merchant balance for {@code payout_clearing}
 *       (POSTED, decision K31) and the hold is released;
 *   <li>{@code failed}: the hold is released only, no entry.
 * </ul>
 *
 * <p>Idempotency is per event: the status transition is a guarded
 * {@code UPDATE … WHERE status IN ('pending', 'in_transit')}, so re-delivering the same event
 * changes nothing (and never posts a second entry or a second outbox event). A {@code pending}
 * payout is included on purpose: the rail's event is authoritative, and it can arrive before the
 * submission transaction recorded {@code in_transit}. All of this runs inside the consumer's
 * transaction, so the effects and the cursor advance commit together.
 */
@Component
public class PayoutEventListener implements ProcessorEventListener {

    static final String PAYOUT_PAID = "payout.paid";
    static final String PAYOUT_FAILED = "payout.failed";

    private static final Logger LOG = LoggerFactory.getLogger(PayoutEventListener.class);

    private final DSLContext dsl;
    private final Payouts payouts;
    private final LedgerAccounts accounts;
    private final LedgerHolds holds;
    private final MerchantLedgers ledgers;
    private final EventPublisher publisher;
    private final Clock clock;

    public PayoutEventListener(DSLContext dsl, Payouts payouts, LedgerAccounts accounts, LedgerHolds holds,
            MerchantLedgers ledgers, EventPublisher publisher, Clock clock) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.payouts = Objects.requireNonNull(payouts, "payouts");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.holds = Objects.requireNonNull(holds, "holds");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(PAYOUT_PAID, PAYOUT_FAILED);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(ProcessorEvent event) {
        String payoutId = text(event, "object_id");
        if (payoutId == null) {
            LOG.warn("processor event {} ({}) carries no object_id; ignoring it", event.id(), event.type());
            return;
        }
        Payout payout = payouts.findAny(payoutId).orElse(null);
        if (payout == null) {
            LOG.warn("processor event {} references unknown payout {}; ignoring it", event.id(), payoutId);
            return;
        }
        switch (event.type()) {
            case PAYOUT_PAID -> paid(payout, event);
            case PAYOUT_FAILED -> failed(payout, event);
            default -> LOG.debug("payout listener does not apply {}", event.type());
        }
    }

    private void paid(Payout payout, ProcessorEvent event) {
        OffsetDateTime now = now();
        int updated = dsl.update(PAYOUTS)
                .set(PAYOUTS.STATUS, PayoutStatus.PAID.wireName())
                .set(PAYOUTS.PROCESSOR_REF, text(event, "processor_ref"))
                .set(PAYOUTS.PAID_AT, OffsetDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC))
                .set(PAYOUTS.UPDATED_AT, now)
                .where(PAYOUTS.ID.eq(payout.id()).and(PAYOUTS.STATUS.in(
                        PayoutStatus.PENDING.wireName(), PayoutStatus.IN_TRANSIT.wireName())))
                .execute();
        if (updated == 0) {
            LOG.debug("payout {} was already resolved; event {} is a replay", payout.id(), event.id());
            return;
        }

        // Dr merchant_balance / Cr payout_clearing (decision K31). The money is already encumbered,
        // so this legal path out of a hold is posted unguarded, exactly like a hold release.
        Account balance = requireAccount(payout, Payouts.MERCHANT_BALANCE_CODE);
        Account clearing = requireAccount(payout, Payouts.PAYOUT_CLEARING_CODE);
        JournalEntry entry = posted(ledgers.engineForMerchant(payout.merchantId()).postWithoutFundsGuard(
                new EntryRequest(EntryType.PAYOUT, "Payout " + payout.id() + " paid", List.of(
                        new PostingRequest(balance.id(), payout.amountMinor(), payout.currency(), Layer.POSTED),
                        new PostingRequest(clearing.id(), -payout.amountMinor(), payout.currency(), Layer.POSTED)))));
        dsl.update(PAYOUTS)
                .set(PAYOUTS.ENTRY_ID, entry.id().value())
                .set(PAYOUTS.UPDATED_AT, now)
                .where(PAYOUTS.ID.eq(payout.id()))
                .execute();
        releaseHold(payout, "Payout paid");
        publish(payout, PAYOUT_PAID, event);
    }

    private void failed(Payout payout, ProcessorEvent event) {
        int updated = dsl.update(PAYOUTS)
                .set(PAYOUTS.STATUS, PayoutStatus.FAILED.wireName())
                .set(PAYOUTS.PROCESSOR_REF, text(event, "processor_ref"))
                .set(PAYOUTS.FAILURE_CODE, text(event, "failure_code"))
                .set(PAYOUTS.UPDATED_AT, now())
                .where(PAYOUTS.ID.eq(payout.id()).and(PAYOUTS.STATUS.in(
                        PayoutStatus.PENDING.wireName(), PayoutStatus.IN_TRANSIT.wireName())))
                .execute();
        if (updated == 0) {
            LOG.debug("payout {} was already resolved; event {} is a replay", payout.id(), event.id());
            return;
        }
        // Failed: only the hold is released, there is no entry (decision K31).
        releaseHold(payout, "Payout failed");
        publish(payout, PAYOUT_FAILED, event);
    }

    private void releaseHold(Payout payout, String reason) {
        if (payout.holdId().isEmpty()) {
            return;
        }
        HoldId holdId = new HoldId(payout.holdId().get());
        Hold hold = holds.find(payout.merchantId(), holdId).orElse(null);
        if (hold == null || hold.state() != HoldState.ACTIVE) {
            LOG.debug("payout {} hold {} is not active; nothing to release", payout.id(), holdId);
            return;
        }
        holds.release(payout.merchantId(), holdId, reason);
    }

    private void publish(Payout payout, String type, ProcessorEvent event) {
        Payout current = payouts.findAny(payout.id()).orElseThrow();
        publisher.publish(new DomainEvent(type, "payout", payout.id(), payout.merchantId(),
                Payouts.canonicalObject(current), event.occurredAt()));
    }

    private Account requireAccount(Payout payout, String code) {
        return accounts.findByCode(payout.merchantId(), code, payout.currency())
                .orElseThrow(() -> new IllegalStateException("merchant " + payout.merchantId() + " has no "
                        + code + " account in " + payout.currency()));
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw new IllegalStateException("a payout resolution entry was rejected: " + rejected.code()
                    + " " + rejected.detail());
        }
        return ((PostResult.Posted) result).entry();
    }

    private static String text(ProcessorEvent event, String key) {
        Object value = event.data().get(key);
        return value == null ? null : value.toString();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
