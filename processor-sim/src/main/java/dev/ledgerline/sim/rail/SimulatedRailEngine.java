package dev.ledgerline.sim.rail;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.DeterministicRandom;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.ProcessorEngine.Delivery;
import dev.ledgerline.sim.SettlementCorruption;
import dev.ledgerline.sim.SettlementCsv;
import dev.ledgerline.sim.SettlementRow;
import dev.ledgerline.sim.SimIds;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The in-memory {@link RailEngine}. One entry per idempotency key; the first call with a key records
 * the request and the first final action on it wins.
 *
 * <p>The fault settings are read through a supplier, so the rail and the card processor share one
 * seed and one set of knobs: the timeout, error and latency settings affect responses, the decline
 * setting is the chance that the payer's bank refuses an accepted request, and the settlement
 * settings corrupt the rail file the way they corrupt the card file.
 */
public final class SimulatedRailEngine implements RailEngine {

    /** The rail charges nothing, so the settled amount is exactly the requested one. */
    private static final long FEE_MINOR = 0;

    private static final SettlementCorruption.Phantom PHANTOM =
            new SettlementCorruption.Phantom(RecordTypes.MONEY_REQUEST, "rail", "mr", FEE_MINOR);

    private final Clock clock;
    private final Supplier<FaultInjection> faults;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> keysByRef = new ConcurrentHashMap<>();

    public SimulatedRailEngine(Clock clock, Supplier<FaultInjection> faults) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    @Override
    public Result create(CreateRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.amountMinor() <= 0) {
            throw new IllegalArgumentException("request amount must be positive: " + request.amountMinor());
        }
        if (request.currency() != CurrencyCode.CAD) {
            throw new IllegalArgumentException("the rail carries CAD only: " + request.currency());
        }
        String key = request.idempotencyKey();
        FaultInjection current = faults.get();
        AtomicBoolean created = new AtomicBoolean();
        Entry entry = entries.computeIfAbsent(key, ignored -> {
            created.set(true);
            String ref = SimIds.derive("rail", current.seed(), key);
            keysByRef.put(ref, key);
            return new Entry(new MoneyRequest(ref, key, request.objectId(), request.merchantRef(),
                    request.payerHandle(), request.amountMinor(), request.currency(), request.memo(),
                    Status.REQUESTED, null, clock.instant(), request.expiresAt(), null), null);
        });
        sleep(DeterministicRandom.latencyMillis(current, key));
        return new Result(asOfNow(entry).request(), true,
                created.get() ? deliveryFault(current, key, "rail-create") : Delivery.DELIVERED);
    }

    @Override
    public Optional<Result> accept(String railRef) {
        return act(railRef, Action.ACCEPT);
    }

    @Override
    public Optional<Result> decline(String railRef) {
        return act(railRef, Action.DECLINE);
    }

    @Override
    public Optional<Result> cancel(String railRef) {
        FaultInjection current = faults.get();
        AtomicBoolean first = new AtomicBoolean();
        return act(railRef, Action.CANCEL, first).map(result -> {
            String key = result.request().idempotencyKey();
            sleep(DeterministicRandom.latencyMillis(current, key));
            return first.get()
                    ? new Result(result.request(), result.applied(), deliveryFault(current, key, "rail-cancel"))
                    : result;
        });
    }

    @Override
    public Optional<MoneyRequest> byRef(String railRef) {
        return entryByRef(railRef).map(entry -> asOfNow(entry).request());
    }

    @Override
    public Optional<MoneyRequest> byIdempotencyKey(String idempotencyKey) {
        return Optional.ofNullable(idempotencyKey).map(entries::get).map(entry -> asOfNow(entry).request());
    }

    @Override
    public String settlementCsv(LocalDate businessDateUtc) {
        Objects.requireNonNull(businessDateUtc, "businessDateUtc");
        List<SettlementRow> rows = new ArrayList<>();
        for (Entry entry : entries.values()) {
            MoneyRequest request = entry.request();
            if (request.status() == Status.ACCEPTED
                    && businessDateUtc.equals(request.resolvedAt().atZone(ZoneOffset.UTC).toLocalDate())) {
                rows.add(SettlementRow.of(RecordTypes.MONEY_REQUEST, request.railRef(), request.idempotencyKey(),
                        request.objectId(), request.merchantRef(), request.currency(), request.amountMinor(),
                        FEE_MINOR, request.resolvedAt()));
            }
        }
        rows.sort(Comparator.comparing(SettlementRow::occurredAt).thenComparing(SettlementRow::processorRef));
        return SettlementCsv.write(businessDateUtc,
                SettlementCorruption.apply(businessDateUtc, rows, faults.get(), PHANTOM));
    }

    private Optional<Result> act(String railRef, Action action) {
        return act(railRef, action, new AtomicBoolean());
    }

    /**
     * Applies the action if the request is still open. Repeating the action that closed it returns
     * the recorded answer; any other action on a closed request is refused.
     */
    private Optional<Result> act(String railRef, Action action, AtomicBoolean first) {
        String key = railRef == null ? null : keysByRef.get(railRef);
        if (key == null) {
            return Optional.empty();
        }
        Entry after = entries.computeIfPresent(key, (ignored, entry) -> {
            Entry current = asOfNow(entry);
            if (current.request().status() != Status.REQUESTED) {
                return entry;
            }
            first.set(true);
            return close(current.request(), action);
        });
        Entry visible = asOfNow(after);
        return Optional.of(new Result(visible.request(), visible.closedBy() == action, Delivery.DELIVERED));
    }

    private Entry close(MoneyRequest request, Action action) {
        return switch (action) {
            case ACCEPT -> {
                String refusal = bankRefusal(request.idempotencyKey());
                yield new Entry(resolved(request, refusal == null ? Status.ACCEPTED : Status.DECLINED, refusal,
                        clock.instant()), action);
            }
            case DECLINE -> new Entry(resolved(request, Status.DECLINED, Codes.PAYER_DECLINED, clock.instant()),
                    action);
            case CANCEL -> new Entry(resolved(request, Status.CANCELLED, null, clock.instant()), action);
        };
    }

    private String bankRefusal(String key) {
        FaultInjection current = faults.get();
        if (DeterministicRandom.stream(current.seed(), key, "rail-accept").nextDouble()
                >= current.declineProbability()) {
            return null;
        }
        return DeterministicRandom.stream(current.seed(), key, "rail-refusal").nextInt(2) == 0
                ? Codes.INSUFFICIENT_FUNDS : Codes.PAYER_BANK_REJECTED;
    }

    /** An open request the clock has carried to its expiry reads as expired. */
    private Entry asOfNow(Entry entry) {
        MoneyRequest request = entry.request();
        if (request.status() != Status.REQUESTED || clock.instant().isBefore(request.expiresAt())) {
            return entry;
        }
        return new Entry(resolved(request, Status.EXPIRED, null, request.expiresAt()), null);
    }

    private static MoneyRequest resolved(MoneyRequest request, Status status, String declineCode, Instant at) {
        return new MoneyRequest(request.railRef(), request.idempotencyKey(), request.objectId(),
                request.merchantRef(), request.payerHandle(), request.amountMinor(), request.currency(),
                request.memo(), status, declineCode, request.createdAt(), request.expiresAt(), at);
    }

    private Optional<Entry> entryByRef(String railRef) {
        return Optional.ofNullable(railRef).map(keysByRef::get).map(entries::get);
    }

    private static Delivery deliveryFault(FaultInjection current, String key, String purpose) {
        double draw = DeterministicRandom.stream(current.seed(), key, purpose).nextDouble();
        if (draw < current.errorProbability()) {
            return Delivery.SERVER_ERROR;
        }
        if (draw < current.errorProbability() + current.timeoutProbability()) {
            return Delivery.TIMED_OUT;
        }
        return Delivery.DELIVERED;
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private enum Action {
        ACCEPT,
        DECLINE,
        CANCEL
    }

    /** The recorded request and the action that closed it, null while it is open. */
    private record Entry(MoneyRequest request, Action closedBy) {
    }
}
