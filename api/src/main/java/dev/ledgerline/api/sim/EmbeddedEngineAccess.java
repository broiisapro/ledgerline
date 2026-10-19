package dev.ledgerline.api.sim;

import dev.ledgerline.api.processor.EmbeddedProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.sim.ProcessorEngine;
import java.lang.reflect.Field;

/**
 * Reaches the in-process simulator engine that the embedded processor adapter owns.
 *
 * <p>The demo console controls fault injection, but the frozen {@code ProcessorClient} port (A7)
 * deliberately has no fault methods — faults are not part of the payments API — and
 * {@code processor.ProcessorClientConfig} builds the engine inline and keeps it private. This is
 * therefore the one place the console reads that engine out of the embedded adapter: exactly one
 * field, resolved once, and a fail-fast error if the adapter's shape ever changes, so a rename can
 * never leave the console silently controlling nothing.
 *
 * <p>A follow-up in {@code api/.../processor/**} (outside this issue's owned files) would replace
 * this with a proper engine bean or accessor; until then, HTTP mode does not need this class at
 * all because it forwards to {@code /sim/v1/faults}.
 */
final class EmbeddedEngineAccess {

    private static final Field ENGINE = engineField();

    private EmbeddedEngineAccess() {
    }

    static ProcessorEngine engine(ProcessorClient client) {
        if (!(client instanceof EmbeddedProcessorClient embedded)) {
            throw new IllegalStateException("embedded fault control needs the embedded processor client, found "
                    + client.getClass().getName());
        }
        try {
            return (ProcessorEngine) ENGINE.get(embedded);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("cannot read the embedded simulator engine", failure);
        }
    }

    private static Field engineField() {
        try {
            Field field = EmbeddedProcessorClient.class.getDeclaredField("engine");
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException missing) {
            throw new IllegalStateException("EmbeddedProcessorClient no longer has an engine field; "
                    + "give the embedded adapter an engine accessor and update EmbeddedEngineAccess", missing);
        }
    }
}
