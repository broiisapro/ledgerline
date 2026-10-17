package dev.ledgerline.core;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Outcome of a state machine lookup: the next state, or the actions that are allowed instead. */
public sealed interface Transition permits Transition.Allowed, Transition.Illegal {

    /** The action is legal; the intent moves to {@code next}. */
    record Allowed(PiState next) implements Transition {}

    /** The action is not legal in the current state; the set lists what is. */
    record Illegal(Set<PiAction> allowed) implements Transition {

        public Illegal {
            // Insertion order is kept so the 409 response lists the actions in table order.
            allowed = Collections.unmodifiableSet(new LinkedHashSet<>(allowed));
        }

        public static Illegal allowing(PiAction... allowed) {
            return new Illegal(new LinkedHashSet<>(java.util.List.of(allowed)));
        }
    }
}
