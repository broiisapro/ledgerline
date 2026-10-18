package dev.ledgerline.api.web.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.ledger.Hold;
import dev.ledgerline.core.EntryId;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** The contract's {@code Hold}: the mutable hold state plus the journal entries that are its money. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HoldResponse(String id, String accountId, long amountMinor, String currency, String state,
                           OffsetDateTime expiresAt, String entryId, String releaseEntryId, String captureEntryId,
                           Long capturedMinor, OffsetDateTime createdAt, OffsetDateTime releasedAt,
                           OffsetDateTime capturedAt) {

    static HoldResponse from(Hold hold) {
        return new HoldResponse(hold.id().value(), hold.accountId().value(), hold.amountMinor(),
                hold.currency().name(), hold.state().wireName(),
                hold.expiresAt().map(instant -> OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)).orElse(null),
                hold.entryId().value(),
                hold.releaseEntryId().map(EntryId::value).orElse(null),
                hold.captureEntryId().map(EntryId::value).orElse(null),
                hold.capturedMinor() == 0 ? null : hold.capturedMinor(),
                OffsetDateTime.ofInstant(hold.createdAt(), ZoneOffset.UTC),
                hold.releasedAt().map(instant -> OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)).orElse(null),
                hold.capturedAt().map(instant -> OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)).orElse(null));
    }
}
