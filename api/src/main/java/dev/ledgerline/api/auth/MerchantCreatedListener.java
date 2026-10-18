package dev.ledgerline.api.auth;

/**
 * Called by {@link MerchantProvisioner} once per new merchant, inside the provisioning
 * transaction.
 *
 * <p>Implementations must do their work with the datasource of the running transaction and must
 * not call anything outside the database (no processor, no webhook), so a merchant can never
 * exist without the rows its listeners are responsible for. The ledger registers
 * {@code ChartOfAccounts} here (issue #25, FR-1.1).
 */
public interface MerchantCreatedListener {

    void merchantCreated(MerchantCreated event);
}
