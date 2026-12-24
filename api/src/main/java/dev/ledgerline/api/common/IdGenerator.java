package dev.ledgerline.api.common;

import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.Ids;
import java.time.Clock;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Mints the prefixed, time-ordered identifiers of every object:
 * {@code <prefix>_<26 lowercase Crockford base32 characters of a UUIDv7>}, built from the injected
 * {@link Clock} and {@link java.security.SecureRandom}.
 *
 * <p>The format itself lives in {@code dev.ledgerline.core.Ids} so the reference ledger, the API and
 * the database share one implementation; this bean binds it to the application clock and adds the
 * typed helpers the API needs.
 */
@Component
public class IdGenerator {

    private final Clock clock;

    public IdGenerator(Clock clock) {
        this.clock = clock;
    }

    public String next(String prefix) {
        return Ids.newId(prefix, clock);
    }

    public AccountId accountId() {
        return Ids.accountId(clock);
    }

    public EntryId entryId() {
        return Ids.entryId(clock);
    }

    public MerchantId merchantId() {
        return new MerchantId(next("mch"));
    }

    /** A supplier for code that needs ids without depending on this bean (for example a builder). */
    public Supplier<String> supplier(String prefix) {
        return () -> next(prefix);
    }
}
