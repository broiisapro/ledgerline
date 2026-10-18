package dev.ledgerline.api.processor;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.ProcessorEngine;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The in-process adapter (decision K17): the simulator engine runs inside the api, which is how the
 * hosted demo runs as a single service.
 *
 * <p>Mapping: an approved operation is {@code Approved(ref, fee)}; a declined one is
 * {@code Declined(code)}; a timeout-injected or 5xx-injected first response is {@code Unknown} with
 * the delivery class as {@code errorClass}, even though the engine already recorded the true
 * outcome; {@code lookup} then returns it (FR-1.14). A payout that the bank rail has not resolved
 * yet is {@code Unknown("pending")} and resolves on replay once the engine clock passes the payout
 * delay.
 *
 * <p>{@code merchant_ref} travels to the simulator in the charge request's {@code metadata}, which
 * is what fills the settlement file's {@code merchant_ref} column; the charge's {@code objectId}
 * fills {@code ledgerline_object_id}. The frozen refund signature carries neither, so refunds
 * created through this port leave both columns empty and are matched by processor reference and
 * idempotency key. A payout's {@code payoutId} becomes the simulator object id and its
 * {@code merchantRef} doubles as the simulated bank destination reference.
 */
public final class EmbeddedProcessorClient implements ProcessorClient {

    static final String MERCHANT_REF_METADATA_KEY = "merchant_ref";

    private final ProcessorEngine engine;

    public EmbeddedProcessorClient(ProcessorEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    @Override
    public ChargeOutcome charge(ChargeRequest request, String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        ProcessorEngine.Result result = engine.charge(new ProcessorEngine.ChargeRequest(
                processorIdempotencyKey,
                request.amountMinor(),
                request.currency(),
                request.paymentMethod(),
                request.objectId(),
                merchantRef(request.metadata()),
                request.description()));
        return switch (result.outcome()) {
            case APPROVED -> result.delivery() == ProcessorEngine.Delivery.DELIVERED
                    ? new ChargeOutcome.Approved(result.processorRef(), result.processorFeeMinor())
                    : new ChargeOutcome.Unknown(errorClass(result.delivery()));
            case DECLINED -> new ChargeOutcome.Declined(result.declineCode());
            case PENDING, FAILED -> new ChargeOutcome.Unknown(errorClass(result.delivery()));
        };
    }

    @Override
    public RefundOutcome refund(String chargeRef, long amountMinor, CurrencyCode currency,
                                String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        ProcessorEngine.Result result = engine.refund(new ProcessorEngine.RefundRequest(
                processorIdempotencyKey, chargeRef, amountMinor, currency, null, null));
        return switch (result.outcome()) {
            case APPROVED -> result.delivery() == ProcessorEngine.Delivery.DELIVERED
                    ? new RefundOutcome.Approved(result.processorRef(), result.processorFeeMinor())
                    : new RefundOutcome.Unknown(errorClass(result.delivery()));
            case DECLINED -> new RefundOutcome.Declined(result.declineCode());
            case PENDING, FAILED -> new RefundOutcome.Unknown(errorClass(result.delivery()));
        };
    }

    @Override
    public Optional<ChargeStatus> lookup(String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        return engine.chargeByIdempotencyKey(processorIdempotencyKey).map(charge -> new ChargeStatus(
                charge.processorRef(),
                charge.outcome() == ProcessorEngine.Outcome.APPROVED
                        ? ProcessorOutcome.APPROVED : ProcessorOutcome.DECLINED,
                charge.declineCode(),
                charge.processorFeeMinor()));
    }

    @Override
    public PayoutOutcome payout(PayoutRequest request, String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        ProcessorEngine.Result result = engine.payout(new ProcessorEngine.PayoutRequest(
                processorIdempotencyKey,
                request.amountMinor(),
                request.currency(),
                request.merchantRef(),
                request.payoutId(),
                request.merchantRef()));
        if (result.delivery() != ProcessorEngine.Delivery.DELIVERED) {
            return new PayoutOutcome.Unknown(errorClass(result.delivery()));
        }
        return switch (result.outcome()) {
            case APPROVED -> new PayoutOutcome.Paid(result.processorRef());
            case FAILED -> new PayoutOutcome.Failed(result.declineCode());
            case PENDING -> new PayoutOutcome.Unknown("pending");
            case DECLINED -> new PayoutOutcome.Failed(result.declineCode());
        };
    }

    @Override
    public EventPage events(String afterCursor, int limit) {
        ProcessorTransactions.ensureNoTransaction();
        List<ProcessorEngine.Event> events = engine.events(afterCursor, limit + 1);
        boolean hasMore = events.size() > limit;
        List<ProcessorEvent> page = events.subList(0, Math.min(events.size(), limit)).stream()
                .map(event -> new ProcessorEvent(event.id(), event.type(), event.occurredAt(), event.data()))
                .toList();
        return new EventPage(page, hasMore ? page.getLast().id() : null);
    }

    @Override
    public SettlementFile settlement(LocalDate businessDateUtc) {
        ProcessorTransactions.ensureNoTransaction();
        byte[] raw = engine.settlementCsv(businessDateUtc).getBytes(StandardCharsets.UTF_8);
        return SettlementCsvParser.parse(businessDateUtc, raw);
    }

    private static String merchantRef(Map<String, String> metadata) {
        return metadata == null ? null : metadata.get(MERCHANT_REF_METADATA_KEY);
    }

    private static String errorClass(ProcessorEngine.Delivery delivery) {
        return switch (delivery) {
            case TIMED_OUT -> "timeout";
            case SERVER_ERROR -> "server_error";
            case DELIVERED -> "unknown";
        };
    }
}
