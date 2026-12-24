package dev.ledgerline.api.rails;

import dev.ledgerline.sim.rail.RailEngine;
import java.util.Optional;

/**
 * The in-process rail engine, empty in HTTP mode. {@link RailClient} has no way to act as the payer,
 * because that is not something a merchant can do; the demo controls reach the engine through this.
 */
public record EmbeddedRailEngine(Optional<RailEngine> engine) {
}
