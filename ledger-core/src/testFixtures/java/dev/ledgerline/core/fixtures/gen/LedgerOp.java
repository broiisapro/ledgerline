package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.RejectionCode;
import java.util.List;
import java.util.Objects;

/**
 * One fully-decided ledger operation the property suite can execute against a
 * {@link dev.ledgerline.core.LedgerService}: create an account, post an entry or reverse one. The
 * op is plain data so the same operations can be replayed against the Postgres-backed ledger in
 * Wave 2.
 *
 * <p>Accounts are referenced by their index in the {@link LedgerSession}'s creation order rather
 * than by id, so one generated sequence can run against any implementation (each implementation
 * mints its own ids). {@link #UNKNOWN_ACCOUNT} is the marker for the deliberately unknown account
 * that the {@code unknown_account} fault injects.
 *
 * <p>{@code expectedRejection} is the outcome the command deliberately provokes (a fault) or
 * {@code null} when the model must predict the outcome (a normal operation, which can still be
 * rejected for insufficient funds or a repeated reversal).
 */
public sealed interface LedgerOp {

    /** Marker for {@link Posting#accountIndex()} when the posting references an account that does not exist. */
    int UNKNOWN_ACCOUNT = -1;

    /** Marker for {@link Post#reversesEntryIndex()} when the entry is not a reversal. */
    int NO_REVERSAL = -1;

    /** Creates an account; the session assigns the code and name. */
    record CreateAccount(AccountType type, CurrencyCode currency, long overdraftLimitMinor) implements LedgerOp {

        public CreateAccount {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(currency, "currency");
            if (overdraftLimitMinor < 0) {
                throw new IllegalArgumentException("overdraft limit can never be negative: " + overdraftLimitMinor);
            }
        }
    }

    /** One planned leg of an entry, resolved to an account id when the op executes. */
    record Posting(int accountIndex, long amountMinor, CurrencyCode currency, Layer layer) {

        public Posting {
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(layer, "layer");
        }
    }

    /**
     * Posts one entry.
     *
     * @param reversesEntryIndex the entry this request reverses, or {@link #NO_REVERSAL}
     * @param expectedRejection the code the request must be rejected with, or {@code null} when the
     *     session's model predicts the outcome
     */
    record Post(EntryType type, String description, List<Posting> postings, int reversesEntryIndex,
                RejectionCode expectedRejection) implements LedgerOp {

        public Post {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(description, "description");
            postings = List.copyOf(Objects.requireNonNull(postings, "postings"));
        }

        public Post(EntryType type, String description, List<Posting> postings) {
            this(type, description, postings, NO_REVERSAL, null);
        }
    }

    /** Reverses the entry at {@code entryIndex} through {@link dev.ledgerline.core.LedgerService#reverse}. */
    record Reverse(int entryIndex, String reason) implements LedgerOp {

        public Reverse {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
