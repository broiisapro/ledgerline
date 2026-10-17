package dev.ledgerline.core.fixtures;

import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Test fixtures shared by the ledger's tests and by later workstreams: predictable ids, a mutable
 * clock and the common two-posting entry shapes.
 */
public final class LedgerFixtures {

    private LedgerFixtures() {
    }

    /** A valid {@code acct_} id that is deterministic and readable: {@code acct_00000000000000000000000042}. */
    public static AccountId accountId(long sequence) {
        return new AccountId("acct_" + String.format(Locale.ROOT, "%026d", sequence));
    }

    /** A valid {@code je_} id, deterministic and readable. */
    public static EntryId entryId(long sequence) {
        return new EntryId("je_" + String.format(Locale.ROOT, "%026d", sequence));
    }

    public static PostingRequest posting(AccountId account, long amountMinor, CurrencyCode currency, Layer layer) {
        return new PostingRequest(account, amountMinor, currency, layer);
    }

    /**
     * A two-posting entry that moves {@code amountMinor} towards {@code to} (debit {@code to}, credit
     * {@code from}), which is how a transfer reads on a ledger.
     */
    public static EntryRequest transfer(AccountId from, AccountId to, long amountMinor, CurrencyCode currency,
                                        Layer layer) {
        return new EntryRequest(EntryType.TRANSFER, "transfer", List.of(
                new PostingRequest(to, amountMinor, currency, layer),
                new PostingRequest(from, Math.negateExact(amountMinor), currency, layer)));
    }

    /** A clock that tests can move: FR-1.7 and FR-1.4 depend on time being observable. */
    public static MutableClock mutableClock(Instant start) {
        return new MutableClock(start);
    }

    /** A {@link Clock} whose instant can be set or advanced without waiting. */
    public static final class MutableClock extends Clock {

        private Instant instant;
        private final ZoneId zone;

        private MutableClock(Instant start) {
            this(start, ZoneOffset.UTC);
        }

        private MutableClock(Instant start, ZoneId zone) {
            this.instant = Objects.requireNonNull(start, "start");
            this.zone = Objects.requireNonNull(zone, "zone");
        }

        public void advance(Duration duration) {
            instant = instant.plus(Objects.requireNonNull(duration, "duration"));
        }

        public void set(Instant newInstant) {
            instant = Objects.requireNonNull(newInstant, "newInstant");
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId otherZone) {
            return new MutableClock(instant, otherZone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
