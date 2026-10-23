package dev.ledgerline.api.processor;

import dev.ledgerline.sim.ProcessorEngine;
import java.time.Clock;
import java.util.Objects;

/**
 * The in-process simulator engine, exposed as a bean while
 * {@code ledgerline.processor.mode=embedded} (decision K17).
 *
 * <p>The frozen {@link ProcessorClient} port (decision A7) deliberately has no fault or clock
 * methods: faults are not part of the payments API. The demo console still has to configure them on
 * the engine the adapter uses, and the engine's business time is the api's injected {@link Clock}.
 * This record is that seam: one engine, one clock, and no reflection. HTTP mode has no such bean
 * because the simulator service owns the engine.
 */
public record EmbeddedProcessorEngine(ProcessorEngine engine, Clock clock) {

    public EmbeddedProcessorEngine {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(clock, "clock");
    }
}
