package dev.ledgerline.api.processor;

import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The port to the simulated card processor and bank rail (PRD section 9). Its signatures
 * are a contract between modules: change them in a pull request of their own.
 *
 * <p>Every call is made outside any database transaction (FR-1.19) and carries a deterministic
 * processor idempotency key, so an unknown outcome is resolved by {@link #lookup(String)} and never
 * by charging again (FR-1.14).
 */
public interface ProcessorClient {

    ChargeOutcome charge(ChargeRequest request, String processorIdempotencyKey);

    RefundOutcome refund(String chargeRef, long amountMinor, CurrencyCode currency, String processorIdempotencyKey);

    /** The processor's answer for a charge it was already asked for; empty until it knows. */
    Optional<ChargeStatus> lookup(String processorIdempotencyKey);

    PayoutOutcome payout(PayoutRequest request, String processorIdempotencyKey);

    /** The dispute and payout feed, ordered by cursor (FR-1.16). */
    EventPage events(String afterCursor, int limit);

    /** The settlement file of one UTC business date (FR-1.23). */
    SettlementFile settlement(LocalDate businessDateUtc);

    /** A charge to be authorized. The payment method is a documented test token or test PAN. */
    record ChargeRequest(String objectId, long amountMinor, CurrencyCode currency, String paymentMethod,
                         String description, Map<String, String> metadata) {}

    /** Outcome of a charge: approved, declined with a code, or unknown because the call failed. */
    sealed interface ChargeOutcome permits ChargeOutcome.Approved, ChargeOutcome.Declined, ChargeOutcome.Unknown {

        record Approved(String processorRef, long processorFeeMinor) implements ChargeOutcome {}

        record Declined(String declineCode) implements ChargeOutcome {}

        /** The caller must not retry with a new key: the recovery worker looks the charge up. */
        record Unknown(String errorClass) implements ChargeOutcome {}
    }

    sealed interface RefundOutcome permits RefundOutcome.Approved, RefundOutcome.Declined, RefundOutcome.Unknown {

        record Approved(String processorRef, long processorFeeMinor) implements RefundOutcome {}

        record Declined(String declineCode) implements RefundOutcome {}

        record Unknown(String errorClass) implements RefundOutcome {}
    }

    /** What the processor currently thinks about a charge, found by idempotency key. */
    record ChargeStatus(String processorRef, ProcessorOutcome outcome, String declineCode, long processorFeeMinor) {}

    /** The vocabulary of the {@code processor_attempts.outcome} column. */
    enum ProcessorOutcome {
        PENDING,
        APPROVED,
        DECLINED,
        UNKNOWN
    }

    /** A payout instruction for the simulated bank rail (FR-1.16). */
    record PayoutRequest(String payoutId, long amountMinor, CurrencyCode currency, String merchantRef,
                         String description) {}

    sealed interface PayoutOutcome permits PayoutOutcome.Paid, PayoutOutcome.Failed, PayoutOutcome.Unknown {

        record Paid(String processorRef) implements PayoutOutcome {}

        record Failed(String failureCode) implements PayoutOutcome {}

        record Unknown(String errorClass) implements PayoutOutcome {}
    }

    /** One event from the processor feed: {@code dispute.opened|won|lost}, {@code payout.paid|failed}. */
    record ProcessorEvent(String id, String type, Instant occurredAt, Map<String, Object> data) {}

    record EventPage(List<ProcessorEvent> events, String nextCursor) {}

    /** One settlement file for one UTC business date, with the hash the reconciliation run records. */
    record SettlementFile(LocalDate businessDateUtc, String sha256, List<SettlementRecord> records) {}

    /** One CSV row of FR-1.23. {@code recordType} is CHARGE, REFUND, DISPUTE, DISPUTE_REVERSAL or PAYOUT. */
    record SettlementRecord(String recordType, String processorRef, String idempotencyKey,
                            String ledgerlineObjectId, String merchantRef, CurrencyCode currency,
                            long grossMinor, long processorFeeMinor, long netMinor, Instant occurredAt) {}
}
