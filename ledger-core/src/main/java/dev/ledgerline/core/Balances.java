package dev.ledgerline.core;

import java.time.Instant;
import java.util.Objects;

/**
 * The three balances of an account in normal-side presentation (FR-1.4), plus the projection
 * version and the instant they were computed for.
 *
 * <p>Storage is signed; these values have already been turned into the account's normal direction
 * by {@link NormalSide#present(long)}, so a positive number always means "the account holds its
 * normal balance".
 */
public record Balances(long posted, long pending, long available, long version, Instant asOf) {

    public Balances {
        Objects.requireNonNull(asOf, "asOf");
    }
}
