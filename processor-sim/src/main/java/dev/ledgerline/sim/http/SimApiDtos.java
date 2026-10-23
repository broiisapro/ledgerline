package dev.ledgerline.sim.http;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.ProcessorEngine;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The wire shapes of {@code /sim/v1} (the simulator is internal; it is not in
 * {@code openapi/ledgerline.yaml}). Field names are snake_case: the app sets Jackson's
 * {@code SNAKE_CASE} naming strategy, and the fault fields carry explicit {@code *_rate} names so
 * they match the contract's {@code FaultInjection} schema exactly.
 */
final class SimApiDtos {

    private SimApiDtos() {
    }

    record ChargeRequestDto(Long amountMinor, String currency, String paymentMethod, String objectId,
                            String merchantRef, String description) {
    }

    record RefundRequestDto(Long amountMinor, String currency, String chargeRef, String objectId,
                            String merchantRef) {
    }

    record PayoutRequestDto(Long amountMinor, String currency, String destinationRef, String objectId,
                            String merchantRef) {
    }

    record ResultDto(String processorRef, String outcome, Long processorFeeMinor, String declineCode,
                     String delivery) {

        static ResultDto from(ProcessorEngine.Result result) {
            return new ResultDto(result.processorRef(), lower(result.outcome()), result.processorFeeMinor(),
                    result.declineCode(), lower(result.delivery()));
        }
    }

    record CardDto(String brand, String last4, Integer expMonth, Integer expYear) {

        static CardDto from(ProcessorEngine.CardSummary card) {
            return card == null ? null
                    : new CardDto(card.brand(), card.last4(), card.expMonth(), card.expYear());
        }
    }

    record DisputeDto(String processorRef, String chargeRef, Long amountMinor, String currency,
                      String openedAt, String resolvedAt, Boolean won, Long feeMinor) {

        static DisputeDto from(ProcessorEngine.Dispute dispute) {
            return dispute == null ? null
                    : new DisputeDto(dispute.processorRef(), dispute.chargeRef(), dispute.amountMinor(),
                            dispute.currency().name(), instant(dispute.openedAt()), instant(dispute.resolvedAt()),
                            dispute.won(), dispute.feeMinor());
        }
    }

    record ChargeDto(String processorRef, String idempotencyKey, String objectId, String merchantRef,
                     Long amountMinor, String currency, String outcome, String declineCode,
                     Long processorFeeMinor, CardDto card, String occurredAt, Long refundedMinor,
                     DisputeDto dispute) {

        static ChargeDto from(ProcessorEngine.Charge charge) {
            return new ChargeDto(charge.processorRef(), charge.idempotencyKey(), charge.objectId(),
                    charge.merchantRef(), charge.amountMinor(), charge.currency().name(),
                    lower(charge.outcome()), charge.declineCode(), charge.processorFeeMinor(),
                    CardDto.from(charge.card()), instant(charge.occurredAt()), charge.refundedMinor(),
                    DisputeDto.from(charge.dispute()));
        }
    }

    record EventDto(String id, String type, String occurredAt, Map<String, Object> data) {

        static EventDto from(ProcessorEngine.Event event) {
            return new EventDto(event.id(), event.type(), instant(event.occurredAt()), event.data());
        }
    }

    record EventPageDto(List<EventDto> events, String nextCursor) {
    }

    record FaultsDto(
            @JsonProperty("decline_rate") Double declineProbability,
            @JsonProperty("timeout_rate") Double timeoutProbability,
            @JsonProperty("error_rate") Double errorProbability,
            @JsonProperty("latency_p50_ms") Long latencyP50Ms,
            @JsonProperty("latency_p99_ms") Long latencyP99Ms,
            @JsonProperty("settlement_drop_rate") Double settlementDropProbability,
            @JsonProperty("settlement_duplicate_rate") Double settlementDuplicateProbability,
            @JsonProperty("settlement_amount_skew_minor") Long settlementAmountSkewMinor,
            @JsonProperty("settlement_phantom_count") Integer settlementPhantomCount,
            @JsonProperty("payout_failure_rate") Double payoutFailureProbability,
            @JsonProperty("seed") Long seed) {

        static FaultsDto from(FaultInjection faults) {
            return new FaultsDto(faults.declineProbability(), faults.timeoutProbability(),
                    faults.errorProbability(), faults.latencyP50Ms(), faults.latencyP99Ms(),
                    faults.settlementDropProbability(), faults.settlementDuplicateProbability(),
                    faults.settlementAmountSkewMinor(), faults.settlementPhantomCount(),
                    faults.payoutFailureProbability(), faults.seed());
        }

        FaultInjection toFaultInjection() {
            return new FaultInjection(
                    required(declineProbability, "decline_rate"),
                    required(timeoutProbability, "timeout_rate"),
                    required(errorProbability, "error_rate"),
                    required(latencyP50Ms, "latency_p50_ms"),
                    required(latencyP99Ms, "latency_p99_ms"),
                    optional(settlementDropProbability),
                    optional(settlementDuplicateProbability),
                    optional(settlementAmountSkewMinor),
                    optionalInt(settlementPhantomCount),
                    optional(payoutFailureProbability),
                    required(seed, "seed"));
        }

        private static double required(Double value, String name) {
            if (value == null) {
                throw new IllegalArgumentException(name + " is required");
            }
            return value;
        }

        private static long required(Long value, String name) {
            if (value == null) {
                throw new IllegalArgumentException(name + " is required");
            }
            return value;
        }

        private static double optional(Double value) {
            return value == null ? 0 : value;
        }

        private static long optional(Long value) {
            return value == null ? 0 : value;
        }

        private static int optionalInt(Integer value) {
            return value == null ? 0 : value;
        }
    }

    record AdvanceClockRequestDto(Long durationSeconds) {
    }

    record ClockDto(String now, Long advancedSeconds) {
    }

    /** The read shape: the current instant only, for callers that must not move it. */
    record ClockNowDto(String now) {
    }

    record ErrorDto(String code, String detail) {
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static String instant(java.time.Instant value) {
        return DateTimeFormatter.ISO_INSTANT.format(value);
    }
}
