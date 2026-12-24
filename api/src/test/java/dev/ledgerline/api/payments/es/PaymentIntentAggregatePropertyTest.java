package dev.ledgerline.api.payments.es;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.ledgerline.api.payments.ReviewStatus;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import dev.ledgerline.core.Transition;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.IntDistribution;
import org.jetbrains.jetCheck.PropertyChecker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The aggregate next to {@link PaymentIntentStateMachine}: on random sequences of legal and illegal
 * events it accepts exactly what the state machine allows, and ends in the same status.
 *
 * <p>The state machine only knows statuses. The {@link Expected} payment next to it keeps the
 * amounts, open refunds and the review, because those can forbid an event the status would allow.
 */
@Tag("property")
class PaymentIntentAggregatePropertyTest {

    private static final int SEQUENCES = 10_000;
    private static final String ID = "pi_1";
    private static final Instant START = Instant.parse("2026-11-01T12:00:00Z");
    private static final long CAPTURED = 10;

    /** Where a step takes its event from. Without {@code CONTINUING}, most payments would end at once. */
    private enum Choice { ANY, LEGAL, CONTINUING }

    /** One attempt to add an event, {@code pick} being its place among those the choice leaves. */
    private record Step(Choice choice, int pick, String refundId, int amount, int seqError) {
    }

    @Test
    void theAggregateAgreesWithTheStateMachine() {
        long seed = Long.getLong("ledgerline.prop.seed", 1L);
        Set<String> tried = new HashSet<>();
        int[] counts = new int[3];

        PropertyChecker.customized()
                .withSeed(seed)
                .withIterationCount(SEQUENCES)
                .silent()
                .forAll(Generator.listsOf(IntDistribution.uniform(1, 40), steps()), sequence -> {
                    counts[0]++;
                    run(sequence, tried, counts);
                    return true;
                });

        System.out.printf("PROPERTY RUN: payment aggregate, %d sequences, %d events accepted, %d rejected, seed %d%n",
                counts[0], counts[1], counts[2], seed);
        // otherwise a property that never gets past the first status would pass as well
        for (PiState state : PiState.values()) {
            for (PaymentIntentEvent event : events("re_1", 1)) {
                String type = PaymentEventJson.type(event);
                assertEquals(true, tried.contains(state + " " + type), () -> type + " was never tried in " + state);
            }
        }
    }

    private static void run(List<Step> sequence, Set<String> tried, int[] counts) {
        Expected expected = new Expected();
        PaymentIntentAggregate actual = PaymentIntentAggregate.empty().apply(new SequencedEvent(ID, 1, START,
                new PaymentIntentEvent.Created("mch_1", CAPTURED, CurrencyCode.CAD, "", Map.of())));
        for (Step step : sequence) {
            PaymentIntentEvent event = choose(step, expected);
            tried.add(expected.status + " " + PaymentEventJson.type(event));
            Instant at = START.plusSeconds(actual.seq());
            PaymentIntentAggregate before = actual;
            if (step.seqError() != 0) {
                SequencedEvent misplaced = new SequencedEvent(ID, before.seq() + 1 + step.seqError(), at, event);
                assertThrows(IllegalPaymentEventException.class, () -> before.apply(misplaced));
            }
            SequencedEvent next = new SequencedEvent(ID, before.seq() + 1, at, event);
            if (expected.allows(event)) {
                expected.accept(event);
                actual = before.apply(next);
                counts[1]++;
            } else {
                assertThrows(IllegalPaymentEventException.class, () -> before.apply(next),
                        () -> event + " in " + expected);
                counts[2]++;
            }
            expected.assertMatches(actual);
        }
    }

    private static PaymentIntentEvent choose(Step step, Expected expected) {
        List<PaymentIntentEvent> events = events(step.refundId(), step.amount());
        List<PaymentIntentEvent> candidates = events.stream()
                .filter(event -> switch (step.choice()) {
                    case ANY -> true;
                    case LEGAL -> expected.allows(event);
                    case CONTINUING -> expected.allows(event) && !expected.endsWith(event);
                })
                .toList();
        List<PaymentIntentEvent> chosen = candidates.isEmpty() ? events : candidates;
        return chosen.get(step.pick() % chosen.size());
    }

    private static List<PaymentIntentEvent> events(String refundId, int amount) {
        return List.of(
                new PaymentIntentEvent.Confirmed("visa", "4242", 12, 2099),
                new PaymentIntentEvent.Canceled(),
                new PaymentIntentEvent.HeldForReview(),
                new PaymentIntentEvent.ReviewApproved(),
                new PaymentIntentEvent.ReviewRejected("risk_rejected"),
                new PaymentIntentEvent.Blocked("risk_blocked"),
                new PaymentIntentEvent.ChargeApproved(1, CAPTURED, "je_capture"),
                new PaymentIntentEvent.ChargeDeclined("generic_decline"),
                new PaymentIntentEvent.ChargeUnknown(),
                new PaymentIntentEvent.RefundReserved(refundId, amount),
                new PaymentIntentEvent.RefundSucceeded(refundId),
                new PaymentIntentEvent.RefundReleased(refundId),
                new PaymentIntentEvent.DisputeOpened("dsp_1"),
                new PaymentIntentEvent.DisputeWon("dsp_1"),
                new PaymentIntentEvent.DisputeLost("dsp_1"),
                new PaymentIntentEvent.Settled("je_settlement"));
    }

    /** The action of the state machine an event needs, or null when the status alone can't forbid it. */
    private static PiAction action(PaymentIntentEvent event) {
        return switch (event) {
            case PaymentIntentEvent.Confirmed _ -> PiAction.CONFIRM;
            case PaymentIntentEvent.Canceled _ -> PiAction.CANCEL;
            case PaymentIntentEvent.ChargeApproved _ -> PiAction.SUCCEED;
            case PaymentIntentEvent.ChargeDeclined _, PaymentIntentEvent.Blocked _,
                    PaymentIntentEvent.ReviewRejected _ -> PiAction.FAIL;
            case PaymentIntentEvent.DisputeOpened _ -> PiAction.DISPUTE_OPENED;
            case PaymentIntentEvent.DisputeWon _ -> PiAction.DISPUTE_WON;
            case PaymentIntentEvent.DisputeLost _ -> PiAction.DISPUTE_LOST;
            case PaymentIntentEvent.HeldForReview _, PaymentIntentEvent.ReviewApproved _,
                    PaymentIntentEvent.ChargeUnknown _, PaymentIntentEvent.RefundReserved _,
                    PaymentIntentEvent.RefundSucceeded _,
                    PaymentIntentEvent.RefundReleased _, PaymentIntentEvent.Settled _,
                    PaymentIntentEvent.Created _, PaymentIntentEvent.Imported _ -> null;
        };
    }

    private static Generator<Step> steps() {
        return Generator.from(environment -> new Step(
                environment.generate(Generator.sampledFrom(Choice.ANY, Choice.LEGAL, Choice.CONTINUING,
                        Choice.CONTINUING, Choice.CONTINUING)),
                environment.generate(Generator.integers(0, 1_000)),
                environment.generate(Generator.sampledFrom("re_1", "re_2", "re_3")),
                environment.generate(Generator.integers(0, (int) CAPTURED)),
                environment.generate(Generator.sampledFrom(0, 0, 0, -1, 1))));
    }

    /** What the payment should look like, with every status taken from the state machine. */
    private static final class Expected {

        private PiState status = PiState.REQUIRES_PAYMENT_METHOD;
        private PiState beforeDispute;
        private ReviewStatus review;
        private ProcessorOutcome outcome;
        private long refunded;
        private final Map<String, Long> open = new HashMap<>();
        private boolean settled;
        private long seq = 1;
        private long version;

        boolean allows(PaymentIntentEvent event) {
            PiAction action = action(event);
            boolean statusAllows = action == null
                    || PaymentIntentStateMachine.next(status, action, beforeDispute) instanceof Transition.Allowed;
            return statusAllows && switch (event) {
                case PaymentIntentEvent.HeldForReview _ ->
                        status == PiState.PROCESSING && review == null && outcome == null;
                case PaymentIntentEvent.Blocked _ -> review == null && outcome == null;
                case PaymentIntentEvent.ReviewApproved _, PaymentIntentEvent.ReviewRejected _ ->
                        review == ReviewStatus.PENDING;
                case PaymentIntentEvent.ChargeApproved _, PaymentIntentEvent.ChargeDeclined _ ->
                        review != ReviewStatus.PENDING;
                case PaymentIntentEvent.ChargeUnknown _ ->
                        status == PiState.PROCESSING && review != ReviewStatus.PENDING;
                case PaymentIntentEvent.RefundReserved e ->
                        (status == PiState.SUCCEEDED || status == PiState.PARTIALLY_REFUNDED)
                                && !open.containsKey(e.refundId())
                                && e.amountMinor() > 0 && refunded + e.amountMinor() <= CAPTURED;
                case PaymentIntentEvent.RefundSucceeded e -> open.containsKey(e.refundId());
                case PaymentIntentEvent.RefundReleased e -> open.containsKey(e.refundId());
                case PaymentIntentEvent.Settled _ -> outcome == ProcessorOutcome.APPROVED && !settled;
                default -> true;
            };
        }

        /** Whether a legal event leads to a status nothing leads out of. */
        boolean endsWith(PaymentIntentEvent event) {
            PiAction action = action(event);
            if (event instanceof PaymentIntentEvent.RefundSucceeded && status != PiState.DISPUTED) {
                return refunded == CAPTURED && open.size() == 1;
            }
            return action != null && next(action).terminal();
        }

        private PiState next(PiAction action) {
            return ((Transition.Allowed) PaymentIntentStateMachine.next(status, action, beforeDispute)).next();
        }

        void accept(PaymentIntentEvent event) {
            PiAction action = action(event);
            PiState before = status;
            if (action != null) {
                status = next(action);
            }
            if (action == PiAction.DISPUTE_OPENED) {
                beforeDispute = before;
            }
            seq++;
            version++;
            switch (event) {
                case PaymentIntentEvent.HeldForReview _ -> review = ReviewStatus.PENDING;
                case PaymentIntentEvent.ReviewApproved _ -> review = ReviewStatus.APPROVED;
                case PaymentIntentEvent.ReviewRejected _ -> review = ReviewStatus.REJECTED;
                case PaymentIntentEvent.ChargeApproved _ -> outcome = ProcessorOutcome.APPROVED;
                case PaymentIntentEvent.ChargeDeclined _ -> outcome = ProcessorOutcome.DECLINED;
                case PaymentIntentEvent.ChargeUnknown _ -> outcome = ProcessorOutcome.UNKNOWN;
                case PaymentIntentEvent.RefundReserved e -> {
                    open.put(e.refundId(), e.amountMinor());
                    refunded += e.amountMinor();
                }
                case PaymentIntentEvent.RefundSucceeded e -> {
                    open.remove(e.refundId());
                    if (status == PiState.DISPUTED) {
                        beforeDispute = PiState.PARTIALLY_REFUNDED;
                    } else if (status == PiState.SUCCEEDED || status == PiState.PARTIALLY_REFUNDED) {
                        status = next(refundedInFull() ? PiAction.REFUND_FULL : PiAction.REFUND_PARTIAL);
                    }
                }
                case PaymentIntentEvent.DisputeWon _ -> {
                    if (status == PiState.PARTIALLY_REFUNDED && refundedInFull()) {
                        status = next(PiAction.REFUND_FULL);
                    }
                }
                case PaymentIntentEvent.RefundReleased e -> refunded -= open.remove(e.refundId());
                case PaymentIntentEvent.Settled _ -> {
                    settled = true;
                    version--;
                }
                default -> {
                }
            }
        }

        private boolean refundedInFull() {
            return refunded == CAPTURED && open.isEmpty();
        }

        void assertMatches(PaymentIntentAggregate actual) {
            assertEquals(Arrays.asList(status, beforeDispute, review, outcome, refunded, open, settled, seq, version),
                    Arrays.asList(actual.status(), actual.statusBeforeDispute(), actual.reviewStatus(),
                            actual.processorOutcome(), actual.amountRefundedMinor(), actual.openRefunds(),
                            actual.settlementEntryId() != null, actual.seq(), actual.version()));
        }

        @Override
        public String toString() {
            return "status=%s beforeDispute=%s review=%s outcome=%s refunded=%d open=%s settled=%s".formatted(status,
                    beforeDispute, review, outcome, refunded, open, settled);
        }
    }
}
