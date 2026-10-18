package dev.ledgerline.sim;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The deterministic simulated card processor and bank rail (FR-1.13).
 *
 * <p>State is per idempotency key: the first call with a key decides the outcome and records it,
 * and every later call returns the recorded answer. Randomness is a pure function of the master
 * seed, the key and the purpose ({@link DeterministicRandom}), so outcomes are independent of call
 * order and stable across restarts. All time comes from the injected {@link Clock}.
 *
 * <p>Card data is reduced by {@link TestCardAllowlist} before anything else happens: the engine
 * stores only brand, last four digits and expiry, and it never logs at all.
 *
 * <p>Amounts must be positive minor-unit values; anything else is a caller bug and throws.
 */
public final class SimulatedProcessorEngine implements ProcessorEngine {

    private final Clock clock;
    private final TestCardAllowlist testCards;
    private final SimulationConfig.Fees fees;
    private final SimulationConfig.Delays delays;
    private final AtomicReference<FaultInjection> faults;

    private final ConcurrentHashMap<String, Operation> operations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Charge> chargesByRef = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> refundedByChargeRef = new ConcurrentHashMap<>();

    public SimulatedProcessorEngine(SimulationConfig config, Clock clock, TestCardAllowlist testCards) {
        Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.testCards = Objects.requireNonNull(testCards, "testCards");
        this.fees = config.fees();
        this.delays = config.delays();
        this.faults = new AtomicReference<>(config.faults());
    }

    /** An engine with the allowlist the simulator ships. */
    public static SimulatedProcessorEngine withBundledTestCards(SimulationConfig config, Clock clock) {
        return new SimulatedProcessorEngine(config, clock, TestCardAllowlist.fromClasspath());
    }

    @Override
    public Result charge(ChargeRequest request) {
        Objects.requireNonNull(request, "request");
        requirePositive(request.amountMinor(), "charge amount");
        AtomicBoolean created = new AtomicBoolean();
        Operation operation = operations.computeIfAbsent(request.idempotencyKey(), key -> {
            created.set(true);
            return createCharge(request);
        });
        ChargeOperation chargeOperation = asCharge(operation, request.idempotencyKey());
        sleep(simulatedLatencyMillis(request.idempotencyKey()));
        return chargeResult(chargeOperation.charge(),
                created.get() ? chargeOperation.firstDelivery() : Delivery.DELIVERED);
    }

    @Override
    public Result refund(RefundRequest request) {
        Objects.requireNonNull(request, "request");
        requirePositive(request.amountMinor(), "refund amount");
        AtomicBoolean created = new AtomicBoolean();
        Operation operation = operations.computeIfAbsent(request.idempotencyKey(), key -> {
            created.set(true);
            return createRefund(request);
        });
        RefundOperation refundOperation = asRefund(operation, request.idempotencyKey());
        sleep(simulatedLatencyMillis(request.idempotencyKey()));
        return refundResult(refundOperation.refund(),
                created.get() ? refundOperation.firstDelivery() : Delivery.DELIVERED);
    }

    @Override
    public Result payout(PayoutRequest request) {
        Objects.requireNonNull(request, "request");
        requirePositive(request.amountMinor(), "payout amount");
        AtomicBoolean created = new AtomicBoolean();
        Operation operation = operations.computeIfAbsent(request.idempotencyKey(), key -> {
            created.set(true);
            return createPayout(request);
        });
        PayoutOperation payoutOperation = asPayout(operation, request.idempotencyKey());
        sleep(simulatedLatencyMillis(request.idempotencyKey()));
        Result state = payoutState(payoutOperation.payout());
        if (created.get()) {
            return new Result(state.outcome(), state.processorRef(), state.processorFeeMinor(),
                    state.declineCode(), payoutOperation.firstDelivery());
        }
        return state;
    }

    @Override
    public Optional<Result> lookup(String idempotencyKey) {
        if (idempotencyKey == null) {
            return Optional.empty();
        }
        Operation operation = operations.get(idempotencyKey);
        if (operation == null) {
            return Optional.empty();
        }
        return Optional.of(switch (operation) {
            case ChargeOperation charge -> chargeResult(charge.charge(), Delivery.DELIVERED);
            case RefundOperation refund -> refundResult(refund.refund(), Delivery.DELIVERED);
            case PayoutOperation payout -> payoutState(payout.payout());
        });
    }

    @Override
    public Optional<Charge> chargeByRef(String processorRef) {
        return Optional.ofNullable(chargesByRef.get(processorRef)).map(this::withRefundedTotal);
    }

    @Override
    public Optional<Charge> chargeByIdempotencyKey(String idempotencyKey) {
        Operation operation = idempotencyKey == null ? null : operations.get(idempotencyKey);
        if (operation instanceof ChargeOperation charge) {
            return Optional.of(withRefundedTotal(charge.charge()));
        }
        return Optional.empty();
    }

    @Override
    public long simulatedLatencyMillis(String idempotencyKey) {
        FaultInjection current = faults();
        if (current.latencyP99Ms() == 0) {
            return 0;
        }
        double draw = DeterministicRandom.stream(current.seed(), idempotencyKey, "latency").nextDouble();
        long p50 = current.latencyP50Ms();
        long p99 = current.latencyP99Ms();
        if (draw < 0.5) {
            return Math.round(draw / 0.5 * p50);
        }
        if (draw < 0.99) {
            return p50 + Math.round((draw - 0.5) / 0.49 * (p99 - p50));
        }
        return p99 + Math.round((draw - 0.99) / 0.01 * p99);
    }

    @Override
    public FaultInjection faults() {
        return faults.get();
    }

    @Override
    public void updateFaults(FaultInjection updated) {
        faults.set(Objects.requireNonNull(updated, "updated"));
    }

    @Override
    public List<Event> events(String afterCursor, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1: " + limit);
        }
        Instant now = clock.instant();
        List<Event> visible = new ArrayList<>();
        for (Operation operation : operations.values()) {
            switch (operation) {
                case ChargeOperation charge -> addDisputeEvents(charge.charge(), now, visible);
                case PayoutOperation payout -> addPayoutEvent(payout.payout(), now, visible);
                case RefundOperation ignored -> {
                }
            }
        }
        visible.sort(Comparator.comparing(Event::occurredAt).thenComparing(Event::id));
        int start = 0;
        if (afterCursor != null && !afterCursor.isBlank()) {
            start = -1;
            for (int index = 0; index < visible.size(); index++) {
                if (visible.get(index).id().equals(afterCursor)) {
                    start = index + 1;
                    break;
                }
            }
            if (start < 0) {
                throw new IllegalArgumentException("unknown event cursor: " + afterCursor);
            }
        }
        return List.copyOf(visible.subList(start, Math.min(visible.size(), start + limit)));
    }

    @Override
    public String settlementCsv(LocalDate businessDateUtc) {
        Objects.requireNonNull(businessDateUtc, "businessDateUtc");
        Instant now = clock.instant();
        List<SettlementRow> rows = new ArrayList<>();
        for (Charge charge : chargesByRef.values()) {
            if (charge.outcome() != Outcome.APPROVED || charge.occurredAt().isAfter(now)) {
                continue;
            }
            rows.add(SettlementRow.of("CHARGE", charge.processorRef(), charge.idempotencyKey(), charge.objectId(),
                    charge.merchantRef(), charge.currency(), charge.amountMinor(), charge.processorFeeMinor(),
                    charge.occurredAt()));
            Dispute dispute = charge.dispute();
            if (dispute == null) {
                continue;
            }
            if (!dispute.openedAt().isAfter(now)) {
                rows.add(SettlementRow.of("DISPUTE", dispute.processorRef(), charge.idempotencyKey(),
                        charge.objectId(), charge.merchantRef(), dispute.currency(),
                        Math.negateExact(dispute.amountMinor()), dispute.feeMinor(), dispute.openedAt()));
            }
            if (dispute.won() && !dispute.resolvedAt().isAfter(now)) {
                rows.add(SettlementRow.of("DISPUTE_REVERSAL", dispute.processorRef(), charge.idempotencyKey(),
                        charge.objectId(), charge.merchantRef(), dispute.currency(),
                        dispute.amountMinor(), 0, dispute.resolvedAt()));
            }
        }
        for (Operation operation : operations.values()) {
            if (operation instanceof RefundOperation refundOperation) {
                Refund refund = refundOperation.refund();
                if (refund.outcome() == Outcome.APPROVED && !refund.occurredAt().isAfter(now)) {
                    rows.add(SettlementRow.of("REFUND", refund.processorRef(), refund.idempotencyKey(),
                            refund.objectId(), refund.merchantRef(), refund.currency(),
                            Math.negateExact(refund.amountMinor()), refund.processorFeeMinor(),
                            refund.occurredAt()));
                }
            } else if (operation instanceof PayoutOperation payoutOperation) {
                Payout payout = payoutOperation.payout();
                if (payout.succeeds() && !payout.resolvesAt().isAfter(now)) {
                    rows.add(SettlementRow.of("PAYOUT", payout.processorRef(), payout.idempotencyKey(),
                            payout.objectId(), payout.merchantRef(), payout.currency(),
                            Math.negateExact(payout.amountMinor()), payout.processorFeeMinor(),
                            payout.resolvesAt()));
                }
            }
        }
        rows.removeIf(row -> !businessDateUtc.equals(row.occurredAt().atZone(ZoneOffset.UTC).toLocalDate()));
        rows.sort(Comparator.comparing(SettlementRow::occurredAt).thenComparing(SettlementRow::processorRef));
        return SettlementCsv.write(businessDateUtc, SettlementCorruption.apply(businessDateUtc, rows, faults()));
    }

    private void addDisputeEvents(Charge charge, Instant now, List<Event> events) {
        Dispute dispute = charge.dispute();
        if (dispute == null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("charge_ref", charge.processorRef());
        data.put("processor_ref", dispute.processorRef());
        data.put("amount_minor", dispute.amountMinor());
        data.put("currency", dispute.currency().name());
        putIfPresent(data, "merchant_ref", charge.merchantRef());
        putIfPresent(data, "object_id", charge.objectId());
        if (!dispute.openedAt().isAfter(now)) {
            events.add(new Event(eventId(charge.idempotencyKey(), EventTypes.DISPUTE_OPENED),
                    EventTypes.DISPUTE_OPENED, dispute.openedAt(), Map.copyOf(data)));
        }
        if (!dispute.resolvedAt().isAfter(now)) {
            String type = dispute.won() ? EventTypes.DISPUTE_WON : EventTypes.DISPUTE_LOST;
            events.add(new Event(eventId(charge.idempotencyKey(), type), type, dispute.resolvedAt(),
                    Map.copyOf(data)));
        }
    }

    private void addPayoutEvent(Payout payout, Instant now, List<Event> events) {
        if (payout.resolvesAt().isAfter(now)) {
            return;
        }
        String type = payout.succeeds() ? EventTypes.PAYOUT_PAID : EventTypes.PAYOUT_FAILED;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("processor_ref", payout.processorRef());
        data.put("amount_minor", payout.amountMinor());
        data.put("currency", payout.currency().name());
        data.put("destination_ref", payout.destinationRef());
        putIfPresent(data, "merchant_ref", payout.merchantRef());
        putIfPresent(data, "object_id", payout.objectId());
        putIfPresent(data, "failure_code", payout.failureCode());
        events.add(new Event(eventId(payout.idempotencyKey(), type), type, payout.resolvesAt(),
                Map.copyOf(data)));
    }

    private String eventId(String idempotencyKey, String type) {
        return SimIds.derive("evt", faults().seed(), idempotencyKey, type);
    }

    private static void putIfPresent(Map<String, Object> data, String key, String value) {
        if (value != null) {
            data.put(key, value);
        }
    }

    private ChargeOperation createCharge(ChargeRequest request) {
        String key = request.idempotencyKey();
        Instant now = clock.instant();
        Optional<TestCardAllowlist.Card> match = testCards.find(request.paymentMethod());
        ChargeOperation created;
        if (match.isEmpty()) {
            created = new ChargeOperation(declinedCharge(request, null, Codes.TEST_MODE_ONLY, null, now),
                    Delivery.DELIVERED);
        } else {
            TestCardAllowlist.Card card = match.get();
            CardSummary summary = new CardSummary(card.brand(), card.last4(), card.expMonth(), card.expYear());
            String ref = SimIds.derive("ch", faults().seed(), key);
            created = switch (card.behaviour()) {
                case DECLINE_GENERIC, DECLINE_INSUFFICIENT_FUNDS ->
                        new ChargeOperation(declinedCharge(request, ref, card.declineCode(), summary, now),
                                Delivery.DELIVERED);
                case TIMEOUT ->
                        new ChargeOperation(approvedCharge(request, ref, summary, now, null), Delivery.TIMED_OUT);
                case DISPUTE_AFTER_SUCCESS -> new ChargeOperation(
                        approvedCharge(request, ref, summary, now, dispute(key, ref, request, now)),
                        Delivery.DELIVERED);
                case SUCCESS -> switch (draw(key, true)) {
                    case DECLINE -> new ChargeOperation(
                            declinedCharge(request, ref, Codes.DO_NOT_HONOR, summary, now), Delivery.DELIVERED);
                    case ERROR -> new ChargeOperation(approvedCharge(request, ref, summary, now, null),
                            Delivery.SERVER_ERROR);
                    case TIMEOUT -> new ChargeOperation(approvedCharge(request, ref, summary, now, null),
                            Delivery.TIMED_OUT);
                    case CLEAN -> new ChargeOperation(approvedCharge(request, ref, summary, now, null),
                            Delivery.DELIVERED);
                };
            };
        }
        if (created.charge().processorRef() != null) {
            chargesByRef.put(created.charge().processorRef(), created.charge());
        }
        return created;
    }

    private RefundOperation createRefund(RefundRequest request) {
        String key = request.idempotencyKey();
        Instant now = clock.instant();
        String ref = SimIds.derive("rf", faults().seed(), key);
        Charge charge = chargesByRef.get(request.chargeRef());
        if (charge == null) {
            return new RefundOperation(declinedRefund(request, ref, Codes.CHARGE_NOT_FOUND, now),
                    Delivery.DELIVERED);
        }
        if (charge.outcome() != Outcome.APPROVED) {
            return new RefundOperation(declinedRefund(request, ref, Codes.CHARGE_NOT_APPROVED, now),
                    Delivery.DELIVERED);
        }
        if (charge.currency() != request.currency()) {
            return new RefundOperation(declinedRefund(request, ref, Codes.CURRENCY_MISMATCH, now),
                    Delivery.DELIVERED);
        }
        AtomicLong refunded = refundedByChargeRef.computeIfAbsent(charge.processorRef(), ignored -> new AtomicLong());
        long total = refunded.addAndGet(request.amountMinor());
        if (total > charge.amountMinor()) {
            refunded.addAndGet(-request.amountMinor());
            return new RefundOperation(declinedRefund(request, ref, Codes.REFUND_EXCEEDS_CHARGE, now),
                    Delivery.DELIVERED);
        }
        return new RefundOperation(approvedRefund(request, ref, now), deliveryFault(key));
    }

    private PayoutOperation createPayout(PayoutRequest request) {
        String key = request.idempotencyKey();
        Instant now = clock.instant();
        String ref = SimIds.derive("bank", faults().seed(), key);
        boolean succeeds = DeterministicRandom.stream(faults().seed(), key, "payout").nextDouble()
                >= faults().payoutFailureProbability();
        String failureCode = succeeds ? null
                : (DeterministicRandom.stream(faults().seed(), key, "payout-failure").nextInt(2) == 0
                        ? Codes.BANK_REJECTED : Codes.ACCOUNT_CLOSED);
        Payout payout = new Payout(ref, key, request.objectId(), request.merchantRef(), request.amountMinor(),
                request.currency(), request.destinationRef(), now, now.plus(delays.payout()), succeeds,
                failureCode, fees.payoutMinor());
        return new PayoutOperation(payout, deliveryFault(key));
    }

    private Charge approvedCharge(ChargeRequest request, String ref, CardSummary summary, Instant now,
                                  Dispute dispute) {
        return new Charge(ref, request.idempotencyKey(), request.objectId(), request.merchantRef(),
                request.amountMinor(), request.currency(), Outcome.APPROVED, null, fees.chargeMinor(),
                summary, now, 0, dispute);
    }

    private Charge declinedCharge(ChargeRequest request, String ref, String declineCode, CardSummary summary,
                                  Instant now) {
        return new Charge(ref, request.idempotencyKey(), request.objectId(), request.merchantRef(),
                request.amountMinor(), request.currency(), Outcome.DECLINED, declineCode, 0,
                summary, now, 0, null);
    }

    private Refund approvedRefund(RefundRequest request, String ref, Instant now) {
        return new Refund(ref, request.idempotencyKey(), request.chargeRef(), request.objectId(),
                request.merchantRef(), request.amountMinor(), request.currency(), Outcome.APPROVED, null,
                fees.refundMinor(), now);
    }

    private Refund declinedRefund(RefundRequest request, String ref, String declineCode, Instant now) {
        return new Refund(ref, request.idempotencyKey(), request.chargeRef(), request.objectId(),
                request.merchantRef(), request.amountMinor(), request.currency(), Outcome.DECLINED, declineCode,
                0, now);
    }

    private Dispute dispute(String key, String chargeRef, ChargeRequest request, Instant now) {
        Instant openedAt = now.plus(delays.disputeOpen());
        Instant resolvedAt = openedAt.plus(delays.disputeResolve());
        boolean won = DeterministicRandom.stream(faults().seed(), key, "dispute").nextBoolean();
        return new Dispute(SimIds.derive("dp", faults().seed(), key), chargeRef, request.amountMinor(),
                request.currency(), openedAt, resolvedAt, won, fees.disputeMinor());
    }

    private Result chargeResult(Charge charge, Delivery delivery) {
        return new Result(charge.outcome(), charge.processorRef(), charge.processorFeeMinor(),
                charge.declineCode(), delivery);
    }

    private Result refundResult(Refund refund, Delivery delivery) {
        return new Result(refund.outcome(), refund.processorRef(), refund.processorFeeMinor(),
                refund.declineCode(), delivery);
    }

    private Result payoutState(Payout payout) {
        if (clock.instant().isBefore(payout.resolvesAt())) {
            return new Result(Outcome.PENDING, payout.processorRef(), payout.processorFeeMinor(), null,
                    Delivery.DELIVERED);
        }
        if (payout.succeeds()) {
            return new Result(Outcome.APPROVED, payout.processorRef(), payout.processorFeeMinor(), null,
                    Delivery.DELIVERED);
        }
        return new Result(Outcome.FAILED, payout.processorRef(), payout.processorFeeMinor(),
                payout.failureCode(), Delivery.DELIVERED);
    }

    private Charge withRefundedTotal(Charge charge) {
        if (charge.processorRef() == null) {
            return charge;
        }
        AtomicLong refunded = refundedByChargeRef.get(charge.processorRef());
        if (refunded == null) {
            return charge;
        }
        return new Charge(charge.processorRef(), charge.idempotencyKey(), charge.objectId(), charge.merchantRef(),
                charge.amountMinor(), charge.currency(), charge.outcome(), charge.declineCode(),
                charge.processorFeeMinor(), charge.card(), charge.occurredAt(), refunded.get(), charge.dispute());
    }

    private Draw draw(String key, boolean withDeclines) {
        FaultInjection current = faults();
        double draw = DeterministicRandom.stream(current.seed(), key, "outcome").nextDouble();
        if (draw < current.errorProbability()) {
            return Draw.ERROR;
        }
        if (draw < current.errorProbability() + current.timeoutProbability()) {
            return Draw.TIMEOUT;
        }
        if (withDeclines && draw < current.errorProbability() + current.timeoutProbability()
                + current.declineProbability()) {
            return Draw.DECLINE;
        }
        return Draw.CLEAN;
    }

    private Delivery deliveryFault(String key) {
        return switch (draw(key, false)) {
            case ERROR -> Delivery.SERVER_ERROR;
            case TIMEOUT -> Delivery.TIMED_OUT;
            case CLEAN, DECLINE -> Delivery.DELIVERED;
        };
    }

    private void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private ChargeOperation asCharge(Operation operation, String key) {
        if (operation instanceof ChargeOperation charge) {
            return charge;
        }
        throw new IllegalArgumentException("idempotency key " + key + " was already used for another operation");
    }

    private RefundOperation asRefund(Operation operation, String key) {
        if (operation instanceof RefundOperation refund) {
            return refund;
        }
        throw new IllegalArgumentException("idempotency key " + key + " was already used for another operation");
    }

    private PayoutOperation asPayout(Operation operation, String key) {
        if (operation instanceof PayoutOperation payout) {
            return payout;
        }
        throw new IllegalArgumentException("idempotency key " + key + " was already used for another operation");
    }

    private static void requirePositive(long amountMinor, String what) {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException(what + " must be positive: " + amountMinor);
        }
    }

    private enum Draw {
        CLEAN,
        DECLINE,
        TIMEOUT,
        ERROR
    }

    private sealed interface Operation permits ChargeOperation, RefundOperation, PayoutOperation {
    }

    private record ChargeOperation(Charge charge, Delivery firstDelivery) implements Operation {
    }

    private record RefundOperation(Refund refund, Delivery firstDelivery) implements Operation {
    }

    private record PayoutOperation(Payout payout, Delivery firstDelivery) implements Operation {
    }
}
