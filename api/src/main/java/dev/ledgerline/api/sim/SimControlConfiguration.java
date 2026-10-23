package dev.ledgerline.api.sim;

import dev.ledgerline.api.processor.EmbeddedProcessorEngine;
import dev.ledgerline.api.processor.ProcessorProperties;
import dev.ledgerline.api.recon.FutureSettlementDateException;
import dev.ledgerline.api.recon.ReconBreakType;
import dev.ledgerline.api.recon.ReconRun;
import dev.ledgerline.api.recon.ReconciliationService;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Demo mode's beans (FR-1.29): everything behind {@code /sim-control/*} exists only while
 * {@code ledgerline.sim.enabled} (bound from {@code LEDGERLINE_DEMO_MODE}) is true, so a normal
 * deployment has no demo surface at all and the paths answer {@code 404}.
 *
 * <p>The console follows the processor mode: embedded mode controls the in-process engine's
 * faults directly through the {@link EmbeddedProcessorEngine} bean, HTTP mode forwards to the
 * simulator service. {@code SettlementRun} adapts Epic 05's {@code ReconciliationService}, so the
 * console's settlement button runs the real reconciliation and reports how many settlement records
 * the file held.
 *
 * <p>The clock survives restarts here (decision K45): {@link DemoClockStore} keeps the last
 * advanced instant, {@link DemoClockRestorer} applies it before the workers start, and
 * {@link WebhookSinkClockClient} optionally moves the reference consumer's verification clock with
 * every advance.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
public class SimControlConfiguration {

    @Bean
    public SettlementRun settlementRun(ReconciliationService reconciliation) {
        return date -> {
            ReconRun run;
            try {
                run = reconciliation.run(date);
            } catch (FutureSettlementDateException future) {
                // the console's contract documents 400 for a bad request
                throw new IllegalArgumentException(future.getMessage());
            }
            return new SettlementRun.Result(run.settlementDate(), recordsWritten(run));
        };
    }

    /**
     * The settlement records the run imported: every file record is classified exactly once as a
     * match or as {@code MISSING_IN_LEDGER}, {@code DUPLICATE} or {@code AMOUNT_MISMATCH}. A
     * {@code MISSING_IN_SETTLEMENT} break is a ledger item with no file record, so it does not
     * count here.
     */
    private static int recordsWritten(ReconRun run) {
        int breakRecords = run.breaksByType().entrySet().stream()
                .filter(entry -> entry.getKey() != ReconBreakType.MISSING_IN_SETTLEMENT)
                .mapToInt(Map.Entry::getValue)
                .sum();
        return run.matchedCount() + breakRecords;
    }

    @Bean
    public SimulatorControlClient simulatorControlClient(ProcessorProperties properties) {
        return new SimulatorControlClient(properties.baseUrl(), properties.connectTimeout(), properties.readTimeout());
    }

    /**
     * The demo clock's restart floor (decision K45). Demo mode only: {@link TimeConfig} keeps
     * building a plain {@code Clock.systemUTC()} when the console is off, and nothing then reads
     * {@code demo_clock}.
     */
    @Bean
    public DemoClockStore demoClockStore(DSLContext dsl) {
        return new DemoClockStore(dsl);
    }

    /** Optional: a blank {@code ledgerline.sim.webhook-sink-url} means the control is skipped. */
    @Bean
    public WebhookSinkClockClient webhookSinkClockClient(SimControlProperties properties) {
        return WebhookSinkClockClient.at(properties.webhookSinkUrl(), Duration.ofSeconds(2));
    }

    /**
     * Restores the persisted clock and catches the simulator up before the scheduled workers
     * start. It is a plain bean because {@code SmartInitializingSingleton} runs after every
     * singleton exists but before the context is refreshed.
     */
    @Bean
    public DemoClockRestorer demoClockRestorer(Clock clock, DemoClockStore store, ProcessorProperties processor,
            SimulatorControlClient simulator) {
        return new DemoClockRestorer(clock, store, processor, simulator);
    }

    @Bean
    public SimControlService simControlService(Clock clock, ProcessorProperties processor,
            ObjectProvider<EmbeddedProcessorEngine> embeddedEngine, SimulatorControlClient simulator,
            SettlementRun settlementRun, DemoClockStore store, WebhookSinkClockClient sink) {
        return switch (processor.mode()) {
            case EMBEDDED -> SimControlService.embedded(clock, requireEngine(embeddedEngine), settlementRun, store, sink);
            case HTTP -> SimControlService.viaSimulator(clock, simulator, settlementRun, store, sink);
        };
    }

    /** Embedded mode always defines the accessor; a missing bean is a wiring bug, not a 500 later. */
    private static EmbeddedProcessorEngine requireEngine(ObjectProvider<EmbeddedProcessorEngine> embeddedEngine) {
        EmbeddedProcessorEngine engine = embeddedEngine.getIfAvailable();
        if (engine == null) {
            throw new IllegalStateException(
                    "ledgerline.processor.mode=embedded needs the EmbeddedProcessorEngine bean");
        }
        return engine;
    }
}
