package dev.ledgerline.api.payouts;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/**
 * One payout (FR-1.16): its amount is encumbered by a hold until the bank rail resolves it. On
 * {@code paid} the payout entry posts and the hold is released; on {@code failed} the hold is only
 * released (decision K31).
 */
public record Payout(String id, MerchantId merchantId, CurrencyCode currency, long amountMinor,
                     PayoutStatus status, LocalDate payoutDate, Optional<String> holdId,
                     Optional<String> processorRef, Optional<EntryId> entryId, Optional<String> failureCode,
                     Instant createdAt, Optional<Instant> paidAt) {

    public Payout {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(payoutDate, "payoutDate");
        holdId = Objects.requireNonNull(holdId, "holdId");
        processorRef = Objects.requireNonNull(processorRef, "processorRef");
        entryId = Objects.requireNonNull(entryId, "entryId");
        failureCode = Objects.requireNonNull(failureCode, "failureCode");
        Objects.requireNonNull(createdAt, "createdAt");
        paidAt = Objects.requireNonNull(paidAt, "paidAt");
    }
}
