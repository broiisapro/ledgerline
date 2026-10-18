package dev.ledgerline.sim;

import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The simulated card processor and bank rail (FR-1.13). A plain library with no Spring in it: the
 * {@code SimHttpApp} exposes it as {@code /sim/v1/...}, and the API embeds it in-process when
 * {@code LEDGERLINE_PROCESSOR_MODE=embedded}, which is how the hosted demo runs as a single
 * service. Both adapters are deterministic given the seed in {@link FaultInjection}.
 *
 * <p>Every operation is idempotent on the caller's idempotency key: a replay returns the recorded
 * answer and never produces a second charge, refund or payout, and it never depends on call order
 * because all randomness is derived per key. Time comes from the injected {@link java.time.Clock}.
 *
 * <p>A fault-injected timeout or 5xx is about the <em>response</em>, not the operation: the engine
 * records the true outcome and hands it back on the first call with a {@link Delivery} marker, while
 * {@link #lookup(String)} always reports the recorded answer (FR-1.14). A replay of the operation
 * returns the recorded answer too.
 */
public interface ProcessorEngine {

    /** What the rail decided. {@code PENDING} is a payout the bank rail has not resolved yet. */
    enum Outcome {
        APPROVED,
        DECLINED,
        PENDING,
        FAILED
    }

    /** How the first response reached (or did not reach) the caller. */
    enum Delivery {
        DELIVERED,
        TIMED_OUT,
        SERVER_ERROR
    }

    /**
     * The rail's answer.
     *
     * @param processorRef the rail's reference, used for lookups and settlement matching; null when
     *     the request never reached the rail (a {@code test_mode_only} rejection)
     * @param processorFeeMinor the rail's own fee, booked by reconciliation
     * @param declineCode why a declined or failed operation was declined, else null
     * @param delivery whether the caller actually received this answer
     */
    record Result(Outcome outcome, String processorRef, long processorFeeMinor, String declineCode,
                  Delivery delivery) {

        public Result {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(delivery, "delivery");
        }

        public boolean approved() {
            return outcome == Outcome.APPROVED;
        }
    }

    /** The reduced form of the card a charge used: never the full number, never the CVC. */
    record CardSummary(String brand, String last4, Integer expMonth, Integer expYear) {}

    /** A charge against a documented test card or test token. */
    record ChargeRequest(String idempotencyKey, long amountMinor, CurrencyCode currency, String paymentMethod,
                         String objectId, String merchantRef, String description) {

        public ChargeRequest {
            requireText(idempotencyKey, "idempotencyKey");
            requireText(paymentMethod, "paymentMethod");
            Objects.requireNonNull(currency, "currency");
        }

        public static ChargeRequest of(String idempotencyKey, long amountMinor, CurrencyCode currency,
                                       String paymentMethod) {
            return new ChargeRequest(idempotencyKey, amountMinor, currency, paymentMethod, null, null, null);
        }
    }

    /** A refund of an approved charge, by the charge's processor reference. */
    record RefundRequest(String idempotencyKey, String chargeRef, long amountMinor, CurrencyCode currency,
                         String objectId, String merchantRef) {

        public RefundRequest {
            requireText(idempotencyKey, "idempotencyKey");
            requireText(chargeRef, "chargeRef");
            Objects.requireNonNull(currency, "currency");
        }

        public static RefundRequest of(String idempotencyKey, String chargeRef, long amountMinor,
                                       CurrencyCode currency) {
            return new RefundRequest(idempotencyKey, chargeRef, amountMinor, currency, null, null);
        }
    }

    /** A payout instruction for the simulated bank rail. */
    record PayoutRequest(String idempotencyKey, long amountMinor, CurrencyCode currency, String destinationRef,
                         String objectId, String merchantRef) {

        public PayoutRequest {
            requireText(idempotencyKey, "idempotencyKey");
            requireText(destinationRef, "destinationRef");
            Objects.requireNonNull(currency, "currency");
        }

        public static PayoutRequest of(String idempotencyKey, long amountMinor, CurrencyCode currency,
                                       String destinationRef) {
            return new PayoutRequest(idempotencyKey, amountMinor, currency, destinationRef, null, null);
        }
    }

    /**
     * A charge the rail has seen.
     *
     * @param outcome APPROVED or DECLINED
     * @param refundedMinor the total refunded so far, in minor units
     * @param dispute the dispute scheduled for a dispute-card charge, else null
     */
    record Charge(String processorRef, String idempotencyKey, String objectId, String merchantRef,
                  long amountMinor, CurrencyCode currency, Outcome outcome, String declineCode,
                  long processorFeeMinor, CardSummary card, Instant occurredAt, long refundedMinor,
                  Dispute dispute) {

        public Charge {
            requireText(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(occurredAt, "occurredAt");
        }
    }

    /**
     * A dispute the rail will announce on the event feed: {@code dispute.opened} at
     * {@code openedAt}, then {@code dispute.won} or {@code dispute.lost} at {@code resolvedAt}.
     *
     * @param won whether the merchant wins the dispute; a won dispute is reversed except the fee
     */
    record Dispute(String processorRef, String chargeRef, long amountMinor, CurrencyCode currency,
                   Instant openedAt, Instant resolvedAt, boolean won, long feeMinor) {

        public Dispute {
            requireText(processorRef, "processorRef");
            requireText(chargeRef, "chargeRef");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(openedAt, "openedAt");
            Objects.requireNonNull(resolvedAt, "resolvedAt");
        }
    }

    /** A refund the rail has seen. */
    record Refund(String processorRef, String idempotencyKey, String chargeRef, String objectId, String merchantRef,
                  long amountMinor, CurrencyCode currency, Outcome outcome, String declineCode,
                  long processorFeeMinor, Instant occurredAt) {

        public Refund {
            requireText(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(occurredAt, "occurredAt");
        }
    }

    /**
     * A payout the bank rail has seen. It is {@code PENDING} until the injected clock passes
     * {@code resolvesAt}, then {@code APPROVED} (paid) or {@code FAILED}.
     *
     * @param succeeds the deterministic decision the rail made when it accepted the instruction
     * @param failureCode why it fails, when it does
     */
    record Payout(String processorRef, String idempotencyKey, String objectId, String merchantRef,
                  long amountMinor, CurrencyCode currency, String destinationRef,
                  Instant occurredAt, Instant resolvesAt, boolean succeeds, String failureCode,
                  long processorFeeMinor) {

        public Payout {
            requireText(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(occurredAt, "occurredAt");
            Objects.requireNonNull(resolvesAt, "resolvesAt");
        }
    }

    /** Decline and failure codes the engine returns. */
    final class Codes {

        public static final String TEST_MODE_ONLY = "test_mode_only";
        public static final String DO_NOT_HONOR = "do_not_honor";
        public static final String CHARGE_NOT_FOUND = "charge_not_found";
        public static final String CHARGE_NOT_APPROVED = "charge_not_approved";
        public static final String CURRENCY_MISMATCH = "currency_mismatch";
        public static final String REFUND_EXCEEDS_CHARGE = "refund_exceeds_charge";
        public static final String BANK_REJECTED = "bank_rejected";
        public static final String ACCOUNT_CLOSED = "account_closed";

        private Codes() {
        }
    }

    /** The event types of the processor feed (FR-1.16). */
    final class EventTypes {

        public static final String DISPUTE_OPENED = "dispute.opened";
        public static final String DISPUTE_WON = "dispute.won";
        public static final String DISPUTE_LOST = "dispute.lost";
        public static final String PAYOUT_PAID = "payout.paid";
        public static final String PAYOUT_FAILED = "payout.failed";

        private EventTypes() {
        }
    }

    /**
     * One event of the feed. Events become visible once the injected clock reaches
     * {@code occurredAt}, and the id is stable for the same seed and inputs, so the cursor
     * {@code id} survives restarts.
     *
     * @param data the event payload; keys are snake_case and the amounts are minor units
     */
    record Event(String id, String type, Instant occurredAt, Map<String, Object> data) {

        public Event {
            requireText(id, "id");
            requireText(type, "type");
            Objects.requireNonNull(occurredAt, "occurredAt");
            Objects.requireNonNull(data, "data");
        }
    }

    /**
     * Charges the card or token and returns the rail's answer. A {@code pm_test_timeout} charge (or
     * a timeout-injected one) still succeeds on the rail: the first response carries
     * {@link Delivery#TIMED_OUT} and {@link #lookup(String)} resolves it.
     */
    Result charge(ChargeRequest request);

    /** Refunds an approved charge, in full or in part. */
    Result refund(RefundRequest request);

    /** Submits a payout to the bank rail; it resolves once the clock passes its {@code resolvesAt}. */
    Result payout(PayoutRequest request);

    /**
     * The rail's recorded answer for an operation, regardless of how its first response was
     * delivered. Empty while the rail has not seen the key.
     */
    Optional<Result> lookup(String idempotencyKey);

    /** A charge by its processor reference, for {@code GET /sim/v1/charges/{ref}}. */
    Optional<Charge> chargeByRef(String processorRef);

    /** A charge by the caller's idempotency key, for {@code GET /sim/v1/charges?idempotency_key=}. */
    Optional<Charge> chargeByIdempotencyKey(String idempotencyKey);

    /**
     * The deterministic simulated latency of the call with this key. The engine sleeps this long
     * inside {@link #charge}, {@link #refund} and {@link #payout}; the timeout hold is applied by
     * the callers because it must outlast a client timeout, not the server's own work.
     */
    long simulatedLatencyMillis(String idempotencyKey);

    /** The current fault settings. */
    FaultInjection faults();

    /** Replaces the fault settings; already-processed keys keep their recorded outcomes. */
    void updateFaults(FaultInjection faults);

    /**
     * The event feed (FR-1.16), ordered by {@code occurredAt} then id, limited to events the clock
     * has reached. {@code afterCursor} is the id of the last event of the previous page; an unknown
     * cursor is a caller error and throws.
     */
    List<Event> events(String afterCursor, int limit);

    /**
     * The FR-1.23 settlement file for one UTC business date (00:00–24:00 UTC), as RFC 4180 CSV
     * with the exact header {@code settlement_date,record_type,...}. Only settled records appear
     * (approved charges and refunds, opened disputes, won-dispute reversals, paid payouts), the
     * fault-configured corruption is applied deterministically, and the same seed and inputs
     * produce byte-identical output.
     */
    String settlementCsv(LocalDate businessDateUtc);

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be present");
        }
    }
}
