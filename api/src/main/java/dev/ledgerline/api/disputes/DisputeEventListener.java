package dev.ledgerline.api.disputes;

import static dev.ledgerline.db.jooq.Tables.DISPUTES;
import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.events.ProcessorEventListener;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Disputes from the processor feed (FR-1.16, decisions K29 and K31):
 *
 * <ul>
 *   <li>{@code dispute.opened}: a forced {@code DISPUTE_DEBIT} for the amount plus the merchant's
 *       {@code dispute_fee_minor} (Dr merchant_balance / Cr processor_receivable / Cr fee_revenue),
 *       a {@code disputes} row, and the intent moves to {@code disputed} with its
 *       {@code status_before_dispute} kept;
 *   <li>{@code dispute.won}: a {@code DISPUTE_REVERSAL} of the amount (the fee is kept) and the
 *       intent returns to its prior state;
 *   <li>{@code dispute.lost}: no entry, the intent is {@code dispute_lost} (terminal).
 * </ul>
 *
 * <p>Idempotency is per event: the {@code disputes} row is inserted with
 * {@code ON CONFLICT (processor_dispute_ref) DO NOTHING}, and the resolution is a guarded update
 * from {@code opened}, so a redelivered page changes nothing. All of this runs inside the
 * consumer's transaction, so the entries, the intent transitions, the published events and the
 * cursor advance commit together.
 */
@Component
public class DisputeEventListener implements ProcessorEventListener {

    static final String DISPUTE_OPENED = "dispute.opened";
    static final String DISPUTE_WON = "dispute.won";
    static final String DISPUTE_LOST = "dispute.lost";

    private static final Logger LOG = LoggerFactory.getLogger(DisputeEventListener.class);

    private final DSLContext dsl;
    private final PaymentIntents intents;
    private final LedgerAccounts accounts;
    private final MerchantLedgers ledgers;
    private final IdGenerator ids;

    public DisputeEventListener(DSLContext dsl, PaymentIntents intents, LedgerAccounts accounts,
            MerchantLedgers ledgers, IdGenerator ids) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(DISPUTE_OPENED, DISPUTE_WON, DISPUTE_LOST);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(ProcessorEvent event) {
        switch (event.type()) {
            case DISPUTE_OPENED -> opened(event);
            case DISPUTE_WON -> won(event);
            case DISPUTE_LOST -> lost(event);
            default -> LOG.debug("dispute listener does not apply {}", event.type());
        }
    }

    private void opened(ProcessorEvent event) {
        String disputeRef = text(event, "processor_ref");
        String intentId = intentIdOf(event);
        if (disputeRef == null || intentId == null) {
            LOG.warn("dispute event {} carries no processor_ref or object_id; ignoring it", event.id());
            return;
        }
        MerchantId merchant = intents.merchantOf(intentId);
        PaymentIntent intent = intents.require(merchant, intentId);
        long amount = longValue(event, "amount_minor").orElse(intent.amountMinor());
        CurrencyCode currency = intent.currency();
        long fee = disputeFee(merchant);

        int inserted = dsl.insertInto(DISPUTES)
                .columns(DISPUTES.ID, DISPUTES.MERCHANT_ID, DISPUTES.PAYMENT_INTENT_ID,
                        DISPUTES.PROCESSOR_DISPUTE_REF, DISPUTES.AMOUNT_MINOR, DISPUTES.FEE_MINOR,
                        DISPUTES.CURRENCY, DISPUTES.STATUS, DISPUTES.OPENED_AT)
                .values(ids.next("dsp"), merchant.value(), intentId, disputeRef, amount, fee, currency.name(),
                        "opened", offset(event.occurredAt()))
                .onConflict(DISPUTES.PROCESSOR_DISPUTE_REF)
                .doNothing()
                .execute();
        if (inserted == 0) {
            LOG.debug("dispute {} was already opened; event {} is a replay", disputeRef, event.id());
            return;
        }
        String disputeId = dsl.select(DISPUTES.ID).from(DISPUTES)
                .where(DISPUTES.PROCESSOR_DISPUTE_REF.eq(disputeRef)).fetchOne(DISPUTES.ID);

        // Dr merchant_balance (amount + fee) / Cr processor_receivable (amount) / Cr fee_revenue (fee)
        // (decision K31). DISPUTE_DEBIT is a forced type: it may overdraw the merchant, and the
        // transition below records that it did.
        Account balance = requireAccount(merchant, "merchant_balance", currency);
        Account receivable = requireAccount(merchant, "processor_receivable", currency);
        List<PostingRequest> postings = new ArrayList<>();
        postings.add(new PostingRequest(balance.id(), Math.addExact(amount, fee), currency, Layer.POSTED));
        postings.add(new PostingRequest(receivable.id(), -amount, currency, Layer.POSTED));
        if (fee > 0) {
            Account feeRevenue = requireAccount(merchant, "fee_revenue", currency);
            postings.add(new PostingRequest(feeRevenue.id(), -fee, currency, Layer.POSTED));
        }
        PostResult result = ledgers.engineForMerchant(merchant).post(new EntryRequest(EntryType.DISPUTE_DEBIT,
                "Dispute " + disputeRef + " opened", postings));
        JournalEntry entry = posted(result);
        boolean overdrawn = result instanceof PostResult.Posted posted && posted.overdrawnByForcedEntry();
        dsl.update(DISPUTES)
                .set(DISPUTES.OPENED_ENTRY_ID, entry.id().value())
                .where(DISPUTES.ID.eq(disputeId))
                .execute();
        intents.transition(intentId, PiAction.DISPUTE_OPENED, "processor",
                overdrawn
                        ? "Dispute " + disputeRef + " opened; the forced debit overdrew the merchant balance"
                        : "Dispute " + disputeRef + " opened");
        LOG.info("dispute {} opened for intent {} ({} {}, fee {})", disputeRef, intentId, amount, currency, fee);
    }

    private void won(ProcessorEvent event) {
        Record dispute = requireDispute(event);
        if (dispute == null) {
            return;
        }
        String disputeRef = dispute.get(DISPUTES.PROCESSOR_DISPUTE_REF);
        int updated = dsl.update(DISPUTES)
                .set(DISPUTES.STATUS, "won")
                .set(DISPUTES.RESOLVED_AT, offset(event.occurredAt()))
                .where(DISPUTES.PROCESSOR_DISPUTE_REF.eq(disputeRef).and(DISPUTES.STATUS.eq("opened")))
                .execute();
        if (updated == 0) {
            LOG.debug("dispute {} was already resolved; event {} is a replay", disputeRef, event.id());
            return;
        }
        MerchantId merchant = new MerchantId(dispute.get(DISPUTES.MERCHANT_ID));
        CurrencyCode currency = CurrencyCode.valueOf(dispute.get(DISPUTES.CURRENCY));
        long amount = dispute.get(DISPUTES.AMOUNT_MINOR);

        // Dr processor_receivable / Cr merchant_balance (decision K31): the amount comes back and the
        // fee stays with the platform. The funds were forced out of the merchant, so the reversal is
        // the legal path back and must not be rejectable.
        Account balance = requireAccount(merchant, "merchant_balance", currency);
        Account receivable = requireAccount(merchant, "processor_receivable", currency);
        JournalEntry entry = posted(ledgers.engineForMerchant(merchant).postWithoutFundsGuard(
                new EntryRequest(EntryType.DISPUTE_REVERSAL, "Dispute " + disputeRef + " won", List.of(
                        new PostingRequest(receivable.id(), amount, currency, Layer.POSTED),
                        new PostingRequest(balance.id(), -amount, currency, Layer.POSTED)))));
        dsl.update(DISPUTES)
                .set(DISPUTES.RESOLUTION_ENTRY_ID, entry.id().value())
                .where(DISPUTES.PROCESSOR_DISPUTE_REF.eq(disputeRef))
                .execute();
        intents.transition(dispute.get(DISPUTES.PAYMENT_INTENT_ID), PiAction.DISPUTE_WON, "processor",
                "Dispute " + disputeRef + " won; the reversal keeps the fee");
    }

    private void lost(ProcessorEvent event) {
        Record dispute = requireDispute(event);
        if (dispute == null) {
            return;
        }
        String disputeRef = dispute.get(DISPUTES.PROCESSOR_DISPUTE_REF);
        int updated = dsl.update(DISPUTES)
                .set(DISPUTES.STATUS, "lost")
                .set(DISPUTES.RESOLVED_AT, offset(event.occurredAt()))
                .where(DISPUTES.PROCESSOR_DISPUTE_REF.eq(disputeRef).and(DISPUTES.STATUS.eq("opened")))
                .execute();
        if (updated == 0) {
            LOG.debug("dispute {} was already resolved; event {} is a replay", disputeRef, event.id());
            return;
        }
        // No entry (decision K31): the debit is permanent.
        intents.transition(dispute.get(DISPUTES.PAYMENT_INTENT_ID), PiAction.DISPUTE_LOST, "processor",
                "Dispute " + disputeRef + " lost");
    }

    private Record requireDispute(ProcessorEvent event) {
        String disputeRef = text(event, "processor_ref");
        if (disputeRef == null) {
            LOG.warn("dispute event {} carries no processor_ref; ignoring it", event.id());
            return null;
        }
        Record row = dsl.selectFrom(DISPUTES).where(DISPUTES.PROCESSOR_DISPUTE_REF.eq(disputeRef)).fetchOne();
        if (row == null) {
            LOG.warn("dispute event {} references unknown dispute {}; ignoring it", event.id(), disputeRef);
        }
        return row;
    }

    /**
     * The intent a dispute event belongs to: the charge's {@code object_id} when the caller sent one,
     * else the payment intent of the charge attempt with that processor reference.
     */
    private String intentIdOf(ProcessorEvent event) {
        String objectId = text(event, "object_id");
        if (objectId != null) {
            return objectId;
        }
        String chargeRef = text(event, "charge_ref");
        if (chargeRef == null) {
            return null;
        }
        return dsl.select(PROCESSOR_ATTEMPTS.OBJECT_ID)
                .from(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.PROCESSOR_REF.eq(chargeRef)
                        .and(PROCESSOR_ATTEMPTS.KIND.eq("charge")))
                .fetchOptional(PROCESSOR_ATTEMPTS.OBJECT_ID)
                .orElse(null);
    }

    /** The chargeback fee is the merchant's configured {@code dispute_fee_minor} (FR-1.16). */
    private long disputeFee(MerchantId merchant) {
        Long fee = dsl.select(MERCHANTS.DISPUTE_FEE_MINOR).from(MERCHANTS)
                .where(MERCHANTS.ID.eq(merchant.value())).fetchOne(MERCHANTS.DISPUTE_FEE_MINOR);
        return fee == null ? 0 : fee;
    }

    private Account requireAccount(MerchantId merchant, String code, CurrencyCode currency) {
        return accounts.findByCode(merchant, code, currency)
                .orElseThrow(() -> new IllegalStateException("merchant " + merchant + " has no "
                        + code + " account in " + currency));
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw new IllegalStateException("a dispute entry was rejected: " + rejected.code() + " "
                    + rejected.detail());
        }
        return ((PostResult.Posted) result).entry();
    }

    private static String text(ProcessorEvent event, String key) {
        Object value = event.data().get(key);
        return value == null ? null : value.toString();
    }

    private static Optional<Long> longValue(ProcessorEvent event, String key) {
        Object value = event.data().get(key);
        return value instanceof Number number ? Optional.of(number.longValue()) : Optional.empty();
    }

    private static OffsetDateTime offset(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
