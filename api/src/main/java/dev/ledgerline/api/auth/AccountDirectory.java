package dev.ledgerline.api.auth;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.USERS;

import dev.ledgerline.api.auth.UserAccount.MerchantAccount;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;

/**
 * Reads the dashboard identity rows: the user behind a session and the merchant it belongs to.
 * Writes live in {@link MerchantProvisioner}; this class is deliberately read-only.
 */
@Component
public class AccountDirectory {

    private final DSLContext dsl;

    public AccountDirectory(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** The user with this email, or empty; the caller compares the password hash. */
    public Optional<UserAccount> findByEmail(String email) {
        return user(USERS.EMAIL.eq(email));
    }

    /** The user with this id; a session whose user disappeared is a {@code 404}. */
    public UserAccount requireUser(String userId) {
        return user(USERS.ID.eq(userId))
                .orElseThrow(() -> new NotFoundException("No such user."));
    }

    /** The merchant fields the session publishes. */
    public MerchantAccount merchant(MerchantId merchantId) {
        return dsl.select(MERCHANTS.ID, MERCHANTS.NAME, MERCHANTS.FEE_BPS, MERCHANTS.FIXED_FEE_MINOR,
                        MERCHANTS.DEFAULT_API_VERSION, MERCHANTS.CREATED_AT)
                .from(MERCHANTS)
                .where(MERCHANTS.ID.eq(merchantId.value()))
                .fetchOptional(record -> new MerchantAccount(
                        MerchantId.of(record.get(MERCHANTS.ID)),
                        record.get(MERCHANTS.NAME),
                        record.get(MERCHANTS.FEE_BPS),
                        record.get(MERCHANTS.FIXED_FEE_MINOR),
                        ApiVersion.parse(record.get(MERCHANTS.DEFAULT_API_VERSION)).orElse(ApiVersion.DEFAULT),
                        record.get(MERCHANTS.CREATED_AT)))
                .orElseThrow(() -> new NotFoundException("No such merchant."));
    }

    private Optional<UserAccount> user(Condition condition) {
        return dsl.select(USERS.ID, USERS.MERCHANT_ID, USERS.EMAIL, USERS.NAME, USERS.ROLE,
                        USERS.PASSWORD_HASH, USERS.CREATED_AT)
                .from(USERS)
                .where(condition)
                .fetchOptional(AccountDirectory::toUser);
    }

    private static UserAccount toUser(Record record) {
        return new UserAccount(
                record.get(USERS.ID),
                MerchantId.of(record.get(USERS.MERCHANT_ID)),
                record.get(USERS.EMAIL),
                record.get(USERS.NAME),
                record.get(USERS.ROLE),
                record.get(USERS.PASSWORD_HASH),
                record.get(USERS.CREATED_AT));
    }
}
