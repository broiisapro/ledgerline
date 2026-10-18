package dev.ledgerline.api.web.payouts;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.payouts.Payout;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * The contract's {@code Payout}. Fields the payout does not have yet (a processor reference before
 * the rail resolves it, an entry before it is paid, a failure code) are omitted rather than
 * serialized as null, because their schema is not nullable.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PayoutResponse(String id, String merchantId, String currency, long amountMinor, String status,
                             LocalDate payoutDate, String processorRef, String holdId, String entryId,
                             String failureCode, OffsetDateTime createdAt, OffsetDateTime paidAt) {

    public static PayoutResponse from(Payout payout) {
        return new PayoutResponse(payout.id(), payout.merchantId().value(), payout.currency().name(),
                payout.amountMinor(), payout.status().wireName(), payout.payoutDate(),
                payout.processorRef().orElse(null), payout.holdId().orElse(null),
                payout.entryId().map(entry -> entry.value()).orElse(null), payout.failureCode().orElse(null),
                OffsetDateTime.ofInstant(payout.createdAt(), ZoneOffset.UTC),
                payout.paidAt().map(instant -> OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)).orElse(null));
    }
}
