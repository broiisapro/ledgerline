package dev.ledgerline.api.web.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.Account;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * The contract's {@code Account}. {@code normal_side} travels as the wire words {@code debit} and
 * {@code credit} ({@link dev.ledgerline.core.NormalSide#wireName()}), never as the enum name.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LedgerAccountResponse(String id, String merchantId, String type, String normalSide, String currency,
                                    String name, long overdraftLimitMinor, Map<String, String> metadata,
                                    OffsetDateTime createdAt) {

    static LedgerAccountResponse from(Account account, MerchantId merchant) {
        return new LedgerAccountResponse(account.id().value(), merchant.value(), account.type().name(),
                account.normalSide().wireName(), account.currency().name(), account.name(),
                account.overdraftLimitMinor(), account.metadata(),
                OffsetDateTime.ofInstant(account.createdAt(), ZoneOffset.UTC));
    }
}
