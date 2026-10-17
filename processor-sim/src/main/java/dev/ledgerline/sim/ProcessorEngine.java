package dev.ledgerline.sim;

import dev.ledgerline.core.CurrencyCode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The simulated card processor and bank rail (FR-1.13). The interface is a skeleton: Epic 02
 * (workstream B) fills in the engine, the fault injection and the settlement writer.
 *
 * <p>Two adapters use it: {@code SimHttpApp} exposes it as {@code /sim/v1/...}, and the API embeds
 * it in-process when {@code LEDGERLINE_PROCESSOR_MODE=embedded}, which is how the hosted demo runs
 * as a single service. Both are deterministic given {@code PROCESSOR_SIM_SEED}.
 */
public interface ProcessorEngine {

    /** What the rail decided. {@code PENDING} is what a timeout looks like from the caller's side. */
    enum Outcome {
        APPROVED,
        DECLINED,
        PENDING,
        FAILED
    }

    /**
     * Result of a charge, refund or payout.
     *
     * @param processorRef the rail's reference, used later for lookups and settlement matching
     * @param processorFeeMinor the rail's own fee, booked by reconciliation
     * @param declineCode the reason, when the outcome is {@code DECLINED}
     */
    record Result(Outcome outcome, String processorRef, long processorFeeMinor, String declineCode) {

        public boolean approved() {
            return outcome == Outcome.APPROVED;
        }
    }

    /** One event of the feed: {@code dispute.opened|won|lost}, {@code payout.paid|failed}. */
    record Event(String id, String type, String occurredAt, Map<String, Object> data) {}

    /** A charge against a documented test card or test token. Idempotent on {@code idempotencyKey}. */
    Result charge(String idempotencyKey, long amountMinor, CurrencyCode currency, String paymentMethod);

    /** A refund of a settled charge. Idempotent on {@code idempotencyKey}. */
    Result refund(String idempotencyKey, String chargeRef, long amountMinor, CurrencyCode currency);

    /** A payout instruction for the simulated bank rail. Idempotent on {@code idempotencyKey}. */
    Result payout(String idempotencyKey, long amountMinor, CurrencyCode currency, String destinationRef);

    /** The rail's answer for something it was already asked about; empty while it does not know. */
    Optional<Result> lookup(String idempotencyKey);

    /** The event feed, ordered by the cursor handed out in the previous page. */
    List<Event> events(String afterCursor, int limit);

    /** The settlement file of one UTC business date, in the CSV format of FR-1.23. */
    String settlementCsv(LocalDate businessDateUtc);
}
