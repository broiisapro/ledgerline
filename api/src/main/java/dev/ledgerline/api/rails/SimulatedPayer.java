package dev.ledgerline.api.rails;

import dev.ledgerline.api.rails.RailClient.RailStatus;
import java.util.Optional;

/**
 * The payer's side of the simulated rail, for the demo controls only. It is not part of
 * {@link RailClient}, because answering a request is not something a merchant can do.
 */
public interface SimulatedPayer {

    /** The payer agrees to pay. Their bank may still refuse, which declines the request. */
    Optional<Answer> accept(String railRef);

    Optional<Answer> decline(String railRef);

    /**
     * How the request stands now; the methods return empty if the rail has no such request.
     *
     * @param applied false if the request had already ended another way
     */
    record Answer(RailStatus status, boolean applied) {
    }
}
