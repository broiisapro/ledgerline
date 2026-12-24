package dev.ledgerline.api.rails;

import dev.ledgerline.sim.rail.RailEngine;
import java.util.Optional;

/** The in-process rail engine, empty in HTTP mode. */
public record EmbeddedRailEngine(Optional<RailEngine> engine) {
}
