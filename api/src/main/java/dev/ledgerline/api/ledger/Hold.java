package dev.ledgerline.api.ledger;

import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A hold (FR-1.5): a mutable state row that reserves funds. The money itself is always in the
 * immutable journal — {@code entryId} is the ENCUMBERED entry that placed the hold, and
 * {@code releaseEntryId}/{@code captureEntryId} are the entries that ended it.
 */
public record Hold(HoldId id, AccountId accountId, long amountMinor, CurrencyCode currency, HoldState state,
                   Optional<Instant> expiresAt, EntryId entryId, Optional<EntryId> releaseEntryId,
                   Optional<EntryId> captureEntryId, long capturedMinor, Instant createdAt,
                   Optional<Instant> releasedAt, Optional<Instant> capturedAt) {

    public Hold {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(state, "state");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(entryId, "entryId");
        releaseEntryId = Objects.requireNonNull(releaseEntryId, "releaseEntryId");
        captureEntryId = Objects.requireNonNull(captureEntryId, "captureEntryId");
        Objects.requireNonNull(createdAt, "createdAt");
        releasedAt = Objects.requireNonNull(releasedAt, "releasedAt");
        capturedAt = Objects.requireNonNull(capturedAt, "capturedAt");
    }

}
