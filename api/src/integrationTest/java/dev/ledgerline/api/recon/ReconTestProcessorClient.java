package dev.ledgerline.api.recon;

import dev.ledgerline.api.processor.EmbeddedProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.ProcessorEngine;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The embedded processor client for the reconciliation tests, with the simulator engine handed back
 * so a test can set settlement corruption at runtime and charge cards without going through the
 * payments endpoints. It is registered {@code @Primary}, so the API's own client bean stays in the
 * context but every reconciliation call goes through this engine.
 */
public final class ReconTestProcessorClient implements ProcessorClient {

    private final ProcessorEngine engine;
    private final EmbeddedProcessorClient delegate;
    private final java.util.Map<LocalDate, SettlementFile> scriptedSettlements = new java.util.concurrent.ConcurrentHashMap<>();

    public ReconTestProcessorClient(ProcessorEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.delegate = new EmbeddedProcessorClient(engine);
    }

    /** Serves a hand-built settlement file for one date, for exact-record tests. */
    public void scriptSettlement(SettlementFile file) {
        scriptSettlement(file.businessDateUtc(), file);
    }

    /** The same, keyed explicitly by the date the file answers for. */
    public void scriptSettlement(LocalDate businessDateUtc, SettlementFile file) {
        scriptedSettlements.put(Objects.requireNonNull(businessDateUtc, "businessDateUtc"),
                Objects.requireNonNull(file, "file"));
    }

    /** Serves the engine's own settlement files again. */
    public void clearScriptedSettlement() {
        scriptedSettlements.clear();
    }

    /** The simulator engine, for corruption settings and direct charges. */
    public ProcessorEngine engine() {
        return engine;
    }

    /** Replaces the engine's fault settings (settlement drop, duplicate and skew). */
    public void faults(FaultInjection faults) {
        engine.updateFaults(faults);
    }

    /** The engine's current fault settings (the seed included). */
    public FaultInjection faults() {
        return engine.faults();
    }

    /** Charges a test card directly on the simulator, for a ledger side that must not exist. */
    public ProcessorEngine.Result simCharge(String idempotencyKey, long amountMinor, CurrencyCode currency,
                                            String paymentMethod) {
        return engine.charge(ProcessorEngine.ChargeRequest.of(idempotencyKey, amountMinor, currency, paymentMethod));
    }

    @Override
    public ChargeOutcome charge(ChargeRequest request, String processorIdempotencyKey) {
        return delegate.charge(request, processorIdempotencyKey);
    }

    @Override
    public RefundOutcome refund(String chargeRef, long amountMinor, CurrencyCode currency,
                                String processorIdempotencyKey) {
        return delegate.refund(chargeRef, amountMinor, currency, processorIdempotencyKey);
    }

    @Override
    public Optional<ChargeStatus> lookup(String processorIdempotencyKey) {
        return delegate.lookup(processorIdempotencyKey);
    }

    @Override
    public PayoutOutcome payout(PayoutRequest request, String processorIdempotencyKey) {
        return delegate.payout(request, processorIdempotencyKey);
    }

    @Override
    public EventPage events(String afterCursor, int limit) {
        return delegate.events(afterCursor, limit);
    }

    @Override
    public SettlementFile settlement(LocalDate businessDateUtc) {
        SettlementFile scripted = scriptedSettlements.get(businessDateUtc);
        return scripted != null ? scripted : delegate.settlement(businessDateUtc);
    }

    /** The record types the file of a date contains, for assertions that do not care about order. */
    public List<String> recordTypes(LocalDate businessDateUtc) {
        return settlement(businessDateUtc).records().stream().map(SettlementRecord::recordType).toList();
    }
}
