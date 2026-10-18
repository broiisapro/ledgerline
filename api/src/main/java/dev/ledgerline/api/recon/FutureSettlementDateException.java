package dev.ledgerline.api.recon;

/**
 * A reconciliation run was requested for a date after the current UTC business date. The contract
 * documents this as {@code 422 invalid_request}; the controller maps it.
 */
public class FutureSettlementDateException extends RuntimeException {

    public FutureSettlementDateException(String message) {
        super(message);
    }
}
