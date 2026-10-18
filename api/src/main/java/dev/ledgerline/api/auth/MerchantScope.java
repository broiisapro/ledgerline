package dev.ledgerline.api.auth;

import dev.ledgerline.api.common.MerchantId;

/**
 * Tenant scoping for a tenant-agnostic domain (decision K10): the {@code LedgerService} port knows
 * nothing about merchants, so every lookup goes through this helper.
 *
 * <p>Usage, in a controller or service that just loaded an object:
 *
 * <pre>{@code
 * Account account = merchantLedgers.forMerchant(currentMerchant.require()).findAccount(id);
 * return MerchantScope.notFoundUnlessOwned(currentMerchant.require(), account.merchantId(), account);
 * }</pre>
 *
 * <p>An object owned by another merchant throws {@link NotFoundException} and the client sees the
 * same {@code 404 not_found} as for an object that does not exist at all.
 */
public final class MerchantScope {

    private MerchantScope() {
    }

    /**
     * Returns {@code value} when {@code objectOwner} is the requesting merchant, and throws
     * {@link NotFoundException} otherwise. Never returns a null check: pass the object and the
     * owner id, not a nullable pair.
     */
    public static <T> T notFoundUnlessOwned(MerchantId requestingMerchant, MerchantId objectOwner, T value) {
        if (!requestingMerchant.equals(objectOwner)) {
            throw new NotFoundException("No such object for this merchant.");
        }
        return value;
    }
}
