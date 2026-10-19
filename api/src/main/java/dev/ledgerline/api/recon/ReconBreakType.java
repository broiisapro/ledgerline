package dev.ledgerline.api.recon;

import java.util.Optional;

/**
 * How a settlement record failed to match the ledger (FR-1.24). The names are the contract's
 * {@code ReconciliationBreakType} values; {@link #jsonName()} is the snake_case key the run's
 * {@code breaks_by_type} report carries.
 *
 * <p>A {@code MISSING_IN_SETTLEMENT} break is a ledger item of the business date with no record in
 * the settlement file; a {@code MISSING_IN_LEDGER} break is a settlement record with no ledger side.
 */
public enum ReconBreakType {

    MISSING_IN_LEDGER("missing_in_ledger"),
    MISSING_IN_SETTLEMENT("missing_in_settlement"),
    DUPLICATE("duplicate"),
    AMOUNT_MISMATCH("amount_mismatch");

    private final String jsonName;

    ReconBreakType(String jsonName) {
        this.jsonName = jsonName;
    }

    /** The key this type has in {@code breaks_by_type}. */
    public String jsonName() {
        return jsonName;
    }

    /** The type named by a {@code breaks_by_type} key, if the key is known. */
    public static Optional<ReconBreakType> fromJsonName(String name) {
        for (ReconBreakType type : values()) {
            if (type.jsonName.equals(name)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
