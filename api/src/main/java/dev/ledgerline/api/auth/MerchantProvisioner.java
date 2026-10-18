package dev.ledgerline.api.auth;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.USERS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.core.CurrencyCode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.jooq.DSLContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Creates a merchant with its owner user, then hands the new merchant to every
 * {@link MerchantCreatedListener} in the same transaction (FR-1.1, decision K11).
 *
 * <p>Either the merchant, its user and everything the listeners create commit together, or none of
 * it exists; a merchant without a chart of accounts would be unusable, so this is deliberately one
 * transaction. The ledger's {@code ChartOfAccounts} is the first listener (issue #25); tests and
 * {@code AuthTestSupport} call this directly because dashboard signup does not exist yet.
 *
 * <p>New merchants write {@link ApiVersion#LATEST} explicitly into {@code default_api_version}
 * (decision K9); the schema's column default of {@code 2026-11-01} is never relied on.
 */
@Component
public class MerchantProvisioner {

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final PasswordEncoder passwords;
    private final TransactionHelper transactions;
    private final List<MerchantCreatedListener> listeners;

    public MerchantProvisioner(DSLContext dsl, IdGenerator ids, Clock clock, PasswordEncoder passwords,
            TransactionHelper transactions, List<MerchantCreatedListener> listeners) {
        this.dsl = dsl;
        this.ids = ids;
        this.clock = clock;
        this.passwords = passwords;
        this.transactions = transactions;
        this.listeners = listeners;
    }

    /**
     * Provisions one merchant. {@code currencies} are the currencies the merchant's chart of
     * accounts is created for; the password is hashed with Argon2id before it is stored.
     */
    public MerchantId create(String name, String email, String password, List<CurrencyCode> currencies) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(email, "email");
        Objects.requireNonNull(password, "password");
        List<CurrencyCode> enabled = List.copyOf(currencies);
        if (enabled.isEmpty()) {
            throw new IllegalArgumentException("a merchant needs at least one currency");
        }

        return transactions.inTransaction(() -> {
            MerchantId merchantId = ids.merchantId();
            OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

            dsl.insertInto(MERCHANTS)
                    .columns(MERCHANTS.ID, MERCHANTS.NAME, MERCHANTS.DEFAULT_API_VERSION, MERCHANTS.CREATED_AT)
                    .values(merchantId.value(), name, ApiVersion.LATEST.value(), now)
                    .execute();

            dsl.insertInto(USERS)
                    .columns(USERS.ID, USERS.MERCHANT_ID, USERS.EMAIL, USERS.NAME, USERS.ROLE,
                            USERS.PASSWORD_HASH, USERS.CREATED_AT)
                    .values(ids.next("usr"), merchantId.value(), email, name, "owner",
                            passwords.encode(password), now)
                    .execute();

            MerchantCreated event = new MerchantCreated(merchantId, name, enabled);
            for (MerchantCreatedListener listener : listeners) {
                listener.merchantCreated(event);
            }
            return merchantId;
        });
    }
}
