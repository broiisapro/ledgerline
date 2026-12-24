package dev.ledgerline.api.web.payments;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.payments.PaymentTimeline;
import dev.ledgerline.api.payments.risk.RiskDecisionView;
import java.time.Instant;
import java.util.List;

/**
 * The contract's {@code PaymentIntentTimeline}: items oldest first, cursor-paged. Only the detail
 * object of the item's {@code type} is present; everything else is null and omitted. {@code risk} is
 * the latest risk decision, omitted for a payment that was never judged.
 */
public record PaymentIntentTimelineResponse(String paymentIntentId, List<TimelineItemResponse> data,
                                            @JsonInclude(JsonInclude.Include.NON_NULL) RiskDecisionView risk,
                                            String nextCursor) {

    static PaymentIntentTimelineResponse from(String paymentIntentId, PaymentTimeline.Timeline timeline) {
        return new PaymentIntentTimelineResponse(paymentIntentId,
                timeline.data().stream().map(TimelineItemResponse::from).toList(), timeline.risk(),
                timeline.nextCursor());
    }

    /** The contract's {@code TimelineItem}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TimelineItemResponse(String type, Instant occurredAt, String summary,
                                       StateTransitionResponse stateTransition,
                                       ProcessorAttemptResponse processorAttempt, String entryId,
                                       String webhookDeliveryId, String refundId) {

        static TimelineItemResponse from(PaymentTimeline.TimelineItem item) {
            return new TimelineItemResponse(item.type(), item.occurredAt(), item.summary(),
                    item.stateTransition() == null ? null : new StateTransitionResponse(
                            item.stateTransition().from(), item.stateTransition().to(),
                            item.stateTransition().actor(), item.stateTransition().reason()),
                    item.processorAttempt() == null ? null : new ProcessorAttemptResponse(
                            item.processorAttempt().attempt(), item.processorAttempt().processorRef(),
                            item.processorAttempt().outcome(), item.processorAttempt().latencyMs()),
                    item.entryId(), item.webhookDeliveryId(), item.refundId());
        }
    }

    /** The contract's state-transition detail. */
    public record StateTransitionResponse(String from, String to, String actor, String reason) {
    }

    /** The contract's processor-attempt detail. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProcessorAttemptResponse(int attempt, String processorRef, String outcome, Integer latencyMs) {
    }
}
