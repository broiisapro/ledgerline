package dev.ledgerline.api.recon;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.rails.MoneyRequestRail;
import dev.ledgerline.api.rails.RailClient;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The reconciliation job of FR-1.24. {@link #run(LocalDate)} fetches the processor's settlement
 * file for a UTC business date <em>outside any transaction</em> (FR-1.19), then in one transaction
 * claims the run row, imports every record, matches each one to the ledger and classifies exactly
 * one outcome per record: matched, {@code MISSING_IN_LEDGER}, {@code MISSING_IN_SETTLEMENT},
 * {@code DUPLICATE} or {@code AMOUNT_MISMATCH}.
 *
 * <p>Business dates are UTC (FR-1.24, {@code SettlementCutoffTest}): a ledger item belongs to the
 * date of its own UTC timestamp, never to a local date. Every amount comparison uses the record
 * type's documented sign from the FR-1.23 CSV: {@code CHARGE} and {@code DISPUTE_REVERSAL} are
 * positive, {@code REFUND}, {@code DISPUTE} and {@code PAYOUT} are negative.
 *
 * <p>The bank rail sends a file of its own, which a run of type {@link ReconRunType#RAIL} matches to
 * the accepted money requests in the same way. Neither run looks at the other's records or items.
 *
 * <p><strong>Re-running a date is idempotent.</strong> A date has at most one run of
 * each type; the first fetch's verdicts are stored in the run row, the settlement records and the
 * breaks, and a later run of the same date answers with that stored report and posts nothing again.
 * Even so, the guards that make the first run safe are database guards, not application
 * checks: the run claim is an upsert that locks the row, a record's file position is unique per
 * run, and an item that already has its settlement entry is never given another.
 */
@Component
public class ReconciliationService {

    private static final Logger LOG = LoggerFactory.getLogger(ReconciliationService.class);

    static final String CHARGE = "CHARGE";
    static final String REFUND = "REFUND";
    static final String DISPUTE = "DISPUTE";
    static final String DISPUTE_REVERSAL = "DISPUTE_REVERSAL";
    static final String PAYOUT = "PAYOUT";
    static final String MONEY_REQUEST = "MONEY_REQUEST";

    /** The chart-of-accounts codes the settlement entries touch (FR-1.1, decision K31). */
    static final String PROCESSOR_RECEIVABLE = "processor_receivable";
    static final String MERCHANT_BALANCE = "merchant_balance";
    static final String FEE_REVENUE = "fee_revenue";
    static final String PROCESSOR_COST = "processor_cost";
    static final String RAIL_CLEARING = "rail_clearing";

    private final ProcessorClient processor;
    private final RailClient rail;
    private final MoneyRequestRail moneyRequests;
    private final ReconciliationRepository repository;
    private final PaymentIntents intents;
    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final EventPublisher events;
    private final MeterRegistry metrics;
    private final Clock clock;

    public ReconciliationService(ProcessorClient processor, RailClient rail, MoneyRequestRail moneyRequests,
            ReconciliationRepository repository, PaymentIntents intents,
            MerchantLedgers ledgers, LedgerAccounts accounts, EventPublisher events, MeterRegistry metrics,
            Clock clock) {
        this.processor = Objects.requireNonNull(processor, "processor");
        this.rail = Objects.requireNonNull(rail, "rail");
        this.moneyRequests = Objects.requireNonNull(moneyRequests, "moneyRequests");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.events = Objects.requireNonNull(events, "events");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Reconciles the card processor's file of one UTC business date and answers with the run report. */
    public ReconRun run(LocalDate settlementDateUtc) {
        return run(ReconRunType.CARD, settlementDateUtc);
    }

    /** Reconciles one file of one UTC business date and answers with the run report. */
    public ReconRun run(ReconRunType type, LocalDate settlementDateUtc) {
        ProcessorClient.SettlementFile file = fetch(type, settlementDateUtc);
        return ledgers.inRetryingTransaction(() -> apply(type, settlementDateUtc, file));
    }

    /**
     * Validates the date against the injected clock and fetches the file, outside any transaction
     * (FR-1.19). A handler with its own idempotency-managed transaction boundary calls this first
     * and then {@link #apply} inside it.
     *
     * <p>The rail's file can name a request whose acceptance hasn't arrived here yet. A date is
     * reconciled only once, so those requests are brought up to date first.
     */
    public ProcessorClient.SettlementFile fetch(ReconRunType type, LocalDate settlementDateUtc) {
        Objects.requireNonNull(settlementDateUtc, "settlementDateUtc");
        LocalDate businessDate = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (settlementDateUtc.isAfter(businessDate)) {
            throw new FutureSettlementDateException("`settlement_date` " + settlementDateUtc
                    + " is after the current business date " + businessDate + ".");
        }
        if (type == ReconRunType.CARD) {
            return processor.settlement(settlementDateUtc);
        }
        ProcessorClient.SettlementFile file = rail.settlement(settlementDateUtc);
        moneyRequests.followUp(file.records().stream()
                .map(ProcessorClient.SettlementRecord::ledgerlineObjectId).filter(Objects::nonNull).toList());
        return file;
    }

    /**
     * The reconciliation transaction body: the caller owns the transaction (and its retries) and
     * the fetched file, which must not be fetched inside a transaction. Re-running a completed date
     * answers with the stored report and posts nothing.
     */
    public ReconRun apply(ReconRunType type, LocalDate settlementDateUtc, ProcessorClient.SettlementFile file) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("apply owns no transaction; the caller must wrap it in one "
                    + "(or call run(...), which does)");
        }
        return reconcile(type, settlementDateUtc, file);
    }

    /** The stored run with this id, if any. */
    public Optional<ReconRun> findRun(String runId) {
        return repository.findRun(runId);
    }

    /** Runs newest first, cursor-paged. */
    public Page<ReconRun> runs(Cursor cursor, int limit) {
        return repository.listRuns(cursor, limit);
    }

    /** A run's breaks in classification order, optionally filtered by type. */
    public Page<ReconBreak> breaks(String runId, Optional<ReconBreakType> type, Cursor cursor, int limit) {
        requireRun(runId);
        return repository.listBreaks(runId, type, cursor, limit);
    }

    /** A run's breaks as the documented RFC 4180 CSV export. */
    public String breaksCsv(String runId) {
        requireRun(runId);
        return ReconCsv.write(repository.breakCsvRows(runId));
    }

    private ReconRun reconcile(ReconRunType type, LocalDate settlementDate, ProcessorClient.SettlementFile file) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String runId = repository.claimRun(type, settlementDate, file.sha256(), now);
        ReconRun existing = repository.findRun(runId)
                .orElseThrow(() -> new IllegalStateException("the claimed run " + runId + " disappeared"));
        if (existing.completedAt() != null) {
            LOG.info("{} reconciliation of {} replayed run {} with the stored report", type.wireName(), settlementDate,
                    runId);
            return existing;
        }

        Map<ReconBreakType, Integer> counts = ReconJson.emptyCounts();
        Set<String> seenReferences = new HashSet<>();
        Set<String> representedItems = new HashSet<>();
        Set<String> merchants = new LinkedHashSet<>();
        int matched = 0;
        int recordNo = 0;
        for (ProcessorClient.SettlementRecord record : file.records()) {
            String recordId = repository.insertRecord(runId, recordNo++, record, settlementDate);
            Classification classification = classify(type, record, runId, seenReferences);
            if (classification.type() == null) {
                matched++;
                representedItems.add(classification.item().key());
                merchants.add(classification.item().merchantId());
                settleMatch(runId, settlementDate, record, recordId, classification);
            } else {
                countBreak(counts, classification.type());
                if (classification.item() != null) {
                    // the record named a ledger item even though it is a break: the item has its
                    // record and must not also be reported as MISSING_IN_SETTLEMENT
                    representedItems.add(classification.item().key());
                    merchants.add(classification.item().merchantId());
                }
                repository.insertBreak(runId, recordId, classification.type(), record.processorRef(),
                        classification.item() == null ? null : classification.item().objectId(),
                        ReconJson.settlementSide(record),
                        classification.item() == null ? null : ReconJson.ledgerSide(classification.item()),
                        classification.detail());
            }
        }
        List<LedgerItem> items = type == ReconRunType.RAIL ? repository.moneyRequestsOf(settlementDate)
                : repository.ledgerItemsOf(settlementDate);
        for (LedgerItem item : items) {
            if (representedItems.contains(item.key())) {
                continue;
            }
            countBreak(counts, ReconBreakType.MISSING_IN_SETTLEMENT);
            merchants.add(item.merchantId());
            repository.insertBreak(runId, null, ReconBreakType.MISSING_IN_SETTLEMENT, item.processorRef(),
                    item.objectId(), null, ReconJson.ledgerSide(item), missingInSettlementDetail(item));
        }
        repository.completeRun(runId, matched, counts, ReconJson.summary(counts), now);
        ReconRun completed = repository.findRun(runId)
                .orElseThrow(() -> new IllegalStateException("the completed run " + runId + " disappeared"));
        publishCompleted(completed, merchants, now);
        LOG.info("reconciled {} {} run {}: matched={} breaks={}", settlementDate, type.wireName(), runId, matched,
                completed.breaksCount());
        return completed;
    }

    /**
     * Counts one classified break and increments {@code ledgerline.recon.breaks{type}} (FR-1.24's
     * metric). Replays do not re-run the classifier, so the counter counts what was classified,
     * never the same break twice.
     */
    private void countBreak(Map<ReconBreakType, Integer> counts, ReconBreakType type) {
        counts.merge(type, 1, Integer::sum);
        metrics.counter("ledgerline.recon.breaks", "type", type.name()).increment();
    }

    /**
     * Publishes {@code reconciliation.completed} to every merchant the run touched: events are
     * scoped to a merchant, and a run is a platform-wide operation, so one event per represented
     * merchant (with the run report as {@code data.object}) is the shape a merchant's webhook
     * endpoint can subscribe to. A run over an empty file touches no merchant and emits none.
     */
    private void publishCompleted(ReconRun run, Set<String> merchants, Instant occurredAt) {
        Map<String, Object> canonical = ReconJson.runObject(run);
        for (String merchantId : merchants) {
            events.publish(new DomainEvent("reconciliation.completed", "reconciliation_run", run.id(),
                    new MerchantId(merchantId), canonical, occurredAt));
        }
    }

    /** A record type that doesn't belong in this kind of file never finds an item. */
    private Optional<LedgerItem> findLedgerItem(ReconRunType type, ProcessorClient.SettlementRecord record) {
        if (type == ReconRunType.RAIL) {
            return MONEY_REQUEST.equals(record.recordType()) ? repository.findMoneyRequest(record.processorRef())
                    : Optional.empty();
        }
        return switch (record.recordType()) {
            case CHARGE -> repository.findCharge(record.processorRef(), record.idempotencyKey());
            case REFUND -> repository.findRefund(record.processorRef(), record.idempotencyKey());
            case PAYOUT -> repository.findPayout(record.processorRef(), record.idempotencyKey());
            case DISPUTE -> repository.findDispute(record.processorRef(), false);
            case DISPUTE_REVERSAL -> repository.findDispute(record.processorRef(), true);
            default -> Optional.empty();
        };
    }

    /**
     * The one verdict for one settlement record (FR-1.24). The order is deliberate: a repeated
     * reference in the file is a duplicate even before the ledger is consulted, a missing ledger
     * item is {@code MISSING_IN_LEDGER}, an amount or currency difference is an
     * {@code AMOUNT_MISMATCH}, and only then can an already-settled item make the record a
     * {@code DUPLICATE} or an undisturbed match can settle it.
     */
    private Classification classify(ReconRunType type, ProcessorClient.SettlementRecord record, String runId,
            Set<String> seenReferences) {
        boolean repeated = !seenReferences.add(record.recordType() + ":" + record.processorRef());
        LedgerItem item = findLedgerItem(type, record).orElse(null);
        if (repeated) {
            return Classification.broken(ReconBreakType.DUPLICATE, item,
                    "The same processor reference appears twice in the settlement file.");
        }
        if (item == null) {
            return Classification.broken(ReconBreakType.MISSING_IN_LEDGER, null, missingInLedgerDetail(record));
        }
        if (item.currency() != record.currency() || item.grossMinor() != expectedLedgerGross(record)) {
            return Classification.broken(ReconBreakType.AMOUNT_MISMATCH, item,
                    amountMismatchDetail(record, item));
        }
        if (type == ReconRunType.RAIL && record.netMinor() != record.grossMinor()) {
            // the rail charges nothing, so the bank must pay the whole amount
            return Classification.broken(ReconBreakType.AMOUNT_MISMATCH, item,
                    "Settlement net differs from its gross, but the rail has no fee.");
        }
        Optional<ReconciliationRepository.PreviousMatch> previous =
                repository.previousMatch(record.recordType(), record.processorRef(), runId);
        if (previous.isPresent()) {
            ReconciliationRepository.PreviousMatch prior = previous.get();
            if (prior.currency() != record.currency() || prior.grossMinor() != record.grossMinor()
                    || prior.processorFeeMinor() != record.processorFeeMinor()) {
                return Classification.broken(ReconBreakType.AMOUNT_MISMATCH, item,
                        "The record differs from the prior run's matched record for the same reference.");
            }
            return Classification.broken(ReconBreakType.DUPLICATE, item,
                    "The ledger item was already settled by a prior run.");
        }
        if (item.settled()) {
            return Classification.broken(ReconBreakType.DUPLICATE, item,
                    "The ledger item was already settled by a prior run.");
        }
        return Classification.matched(item);
    }

    /** The ledger amount a record's signed gross should equal. */
    static long expectedLedgerGross(ProcessorClient.SettlementRecord record) {
        return switch (record.recordType()) {
            case REFUND, DISPUTE, PAYOUT -> Math.negateExact(record.grossMinor());
            default -> record.grossMinor();
        };
    }

    private static String missingInLedgerDetail(ProcessorClient.SettlementRecord record) {
        return "The settlement file has a " + record.recordType().toLowerCase(Locale.ROOT)
                + " the ledger never saw.";
    }

    private static String missingInSettlementDetail(LedgerItem item) {
        return "The ledger's " + item.objectType().replace('_', ' ') + " " + item.objectId()
                + " has no record in the settlement file.";
    }

    private static String amountMismatchDetail(ProcessorClient.SettlementRecord record, LedgerItem item) {
        long expected = expectedLedgerGross(record);
        if (record.currency() != item.currency()) {
            return "Settlement currency " + record.currency() + " differs from the ledger's " + item.currency() + ".";
        }
        long difference = Math.subtractExact(expected, item.grossMinor());
        String direction = difference < 0 ? "below" : "above";
        return "Settlement gross is " + Math.abs(difference) + " minor units " + direction
                + " the ledger amount.";
    }

    private void requireRun(String runId) {
        if (repository.findRun(runId).isEmpty()) {
            throw new NotFoundException("No such reconciliation run: " + runId);
        }
    }

    /**
     * Settles one matched record (FR-1.12, decision K31): a matched {@code CHARGE} gets one
     * {@code SETTLEMENT} entry that negates the capture's PENDING postings and writes equal POSTED
     * postings plus the processor's own fee, a matched {@code REFUND} gets the entry that moves its
     * PENDING postings to POSTED, and {@code DISPUTE}, {@code DISPUTE_REVERSAL} and {@code PAYOUT}
     * are matched without new entries.
     *
     * <p>A charge is settled through {@link PaymentIntents}, which keeps the history of a payment;
     * the other items by a conditional update. Either refuses an item that another writer settled
     * between the read and the write, so the whole run transaction retries and reclassifies the
     * record as a {@code DUPLICATE}. The entry posted just before the refusal rolls back
     * with the transaction, which is what keeps a re-run from ever double-posting.
     */
    private void settleMatch(String runId, LocalDate settlementDate, ProcessorClient.SettlementRecord record,
            String recordId, Classification classification) {
        LedgerItem item = classification.item();
        String linkedEntry = item.entryId();
        switch (record.recordType()) {
            case CHARGE -> {
                String entryId = postChargeSettlement(item, record, runId, settlementDate);
                if (!intents.recordSettled(item.objectId(), entryId)) {
                    throw new ConcurrencyConflictException("payment intent " + item.objectId()
                            + " was settled by another writer; the reconciliation run must be retried");
                }
                linkedEntry = entryId;
            }
            case REFUND -> {
                String entryId = postRefundSettlement(item, record, runId, settlementDate);
                if (!repository.settleRefund(item.objectId(), entryId)) {
                    throw new ConcurrencyConflictException("refund " + item.objectId()
                            + " was settled by another writer; the reconciliation run must be retried");
                }
                linkedEntry = entryId;
            }
            case MONEY_REQUEST -> {
                String entryId = postMoneyRequestSettlement(item, record, runId, settlementDate);
                if (!repository.settleMoneyRequest(item.objectId(), entryId,
                        clock.instant().truncatedTo(ChronoUnit.MICROS))) {
                    throw new ConcurrencyConflictException("money request " + item.objectId()
                            + " was settled by another writer; the reconciliation run must be retried");
                }
                linkedEntry = entryId;
            }
            default -> {
                // DISPUTE, DISPUTE_REVERSAL and PAYOUT settle without new entries (K31)
            }
        }
        repository.markRecordMatched(recordId, linkedEntry);
    }

    /** The settlement entry of a charge: PENDING negated, POSTED copies, plus the processor fee. */
    private String postChargeSettlement(LedgerItem item, ProcessorClient.SettlementRecord record,
            String runId, LocalDate settlementDate) {
        CurrencyCode currency = item.currency();
        long gross = item.grossMinor();
        long platformFee = item.platformFeeMinor();
        long net = Math.subtractExact(gross, platformFee);
        long processorFee = record.processorFeeMinor();
        Account receivable = account(item.merchantId(), PROCESSOR_RECEIVABLE, currency);
        Account balance = account(item.merchantId(), MERCHANT_BALANCE, currency);
        Account feeRevenue = account(item.merchantId(), FEE_REVENUE, currency);
        List<PostingRequest> postings = new ArrayList<>(List.of(
                new PostingRequest(receivable.id(), Math.negateExact(gross), currency, Layer.PENDING),
                new PostingRequest(balance.id(), net, currency, Layer.PENDING),
                new PostingRequest(feeRevenue.id(), platformFee, currency, Layer.PENDING),
                new PostingRequest(receivable.id(), gross, currency, Layer.POSTED),
                new PostingRequest(balance.id(), Math.negateExact(net), currency, Layer.POSTED),
                new PostingRequest(feeRevenue.id(), Math.negateExact(platformFee), currency, Layer.POSTED)));
        if (processorFee > 0) {
            Account processorCost = account(item.merchantId(), PROCESSOR_COST, currency);
            postings.add(new PostingRequest(processorCost.id(), processorFee, currency, Layer.POSTED));
            postings.add(new PostingRequest(receivable.id(), Math.negateExact(processorFee), currency,
                    Layer.POSTED));
        }
        return postSettlement(item, postings, record, runId, settlementDate);
    }

    /** The settlement entry of a refund: its PENDING postings are negated and written POSTED. */
    private String postRefundSettlement(LedgerItem item, ProcessorClient.SettlementRecord record,
            String runId, LocalDate settlementDate) {
        return postSettlement(item, pendingToPosted(item, MERCHANT_BALANCE, PROCESSOR_RECEIVABLE), record, runId,
                settlementDate);
    }

    /** The settlement entry of a money request, moved from PENDING to POSTED like a refund. */
    private String postMoneyRequestSettlement(LedgerItem item, ProcessorClient.SettlementRecord record,
            String runId, LocalDate settlementDate) {
        return postSettlement(item, pendingToPosted(item, RAIL_CLEARING, MERCHANT_BALANCE), record, runId,
                settlementDate);
    }

    /** Takes back the item's PENDING debit and credit and writes them POSTED. */
    private List<PostingRequest> pendingToPosted(LedgerItem item, String debitCode, String creditCode) {
        CurrencyCode currency = item.currency();
        long amount = item.grossMinor();
        Account debit = account(item.merchantId(), debitCode, currency);
        Account credit = account(item.merchantId(), creditCode, currency);
        return List.of(
                new PostingRequest(debit.id(), Math.negateExact(amount), currency, Layer.PENDING),
                new PostingRequest(credit.id(), amount, currency, Layer.PENDING),
                new PostingRequest(debit.id(), amount, currency, Layer.POSTED),
                new PostingRequest(credit.id(), Math.negateExact(amount), currency, Layer.POSTED));
    }

    private String postSettlement(LedgerItem item, List<PostingRequest> postings,
            ProcessorClient.SettlementRecord record, String runId, LocalDate settlementDate) {
        EntryRequest request = new EntryRequest(EntryType.SETTLEMENT, "settlement of " + record.recordType()
                + " " + record.processorRef(), postings, Optional.empty(), Map.of(
                        "reconciliation_run", runId,
                        "settlement_date", settlementDate.toString(),
                        "record_type", record.recordType(),
                        "processor_ref", item.processorRef() == null ? record.processorRef() : item.processorRef()));
        // the PENDING funds are already encumbered by the capture; the settlement must not be
        // rejectable by the FR-1.6 guard, exactly as a hold release is not
        PostResult result = ledgers.engineForMerchant(new MerchantId(item.merchantId()))
                .postWithoutFundsGuard(request);
        if (result instanceof PostResult.Posted posted) {
            return posted.entry().id().value();
        }
        PostResult.Rejected rejected = (PostResult.Rejected) result;
        throw new IllegalStateException("the settlement entry of " + record.processorRef() + " was rejected: "
                + rejected.code() + " " + rejected.detail());
    }

    private Account account(String merchantId, String code, CurrencyCode currency) {
        return accounts.findByCode(new MerchantId(merchantId), code, currency)
                .orElseThrow(() -> new IllegalStateException("the chart of accounts is missing " + code
                        + " " + currency + " for merchant " + merchantId));
    }

    /** What happened to one record: the break type, or {@code null} when the record matched. */
    private record Classification(ReconBreakType type, LedgerItem item, String detail) {

        static Classification matched(LedgerItem item) {
            return new Classification(null, item, "");
        }

        static Classification broken(ReconBreakType type, LedgerItem item, String detail) {
            return new Classification(type, item, detail);
        }
    }
}
