package dev.ledgerline.api.iso20022;

import dev.ledgerline.api.iso20022.CreditTransferInitiation.Party;
import dev.ledgerline.api.iso20022.InterbankTransfer.Payer;
import dev.ledgerline.api.rails.MoneyRequest;
import dev.ledgerline.api.rails.MoneyRequestStatus;
import dev.ledgerline.core.Money;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Turns an accepted money request into the transfer the payer's bank would send. The message depends
 * only on the request and the merchant's name, so exporting it again gives the same message.
 */
public final class MoneyRequestMessages {

    /** The simulated banks on both ends of the rail. */
    static final String PAYERS_BANK = "SIMULATED-PAYER-BANK";
    static final String MERCHANTS_BANK = PayoutMessages.LEDGERLINE_BANK;

    private MoneyRequestMessages() {
    }

    /** @throws IllegalArgumentException unless the request was accepted */
    public static InterbankTransfer transfer(MoneyRequest request, String merchantName) {
        if (request.status() != MoneyRequestStatus.ACCEPTED) {
            throw new IllegalArgumentException("only an accepted money request has a transfer: " + request.id());
        }
        Instant acceptedAt = request.resolvedAt().orElseThrow();
        // the simulated bank knows a merchant's account by the merchant id
        String account = request.merchantId().value();
        return new InterbankTransfer(request.id(), acceptedAt,
                // the rail settles a request on the UTC day it was accepted
                acceptedAt.atZone(ZoneOffset.UTC).toLocalDate(), request.id(), request.railRef().orElseThrow(),
                Money.of(request.amountMinor(), request.currency()),
                new Payer(Iso20022Text.clean(request.payerHandle(), CreditTransferInitiation.MAX_NAME, "Unknown"),
                        Iso20022Text.clean(request.payerHandle(), InterbankTransfer.MAX_ALIAS, "Unknown")),
                PAYERS_BANK,
                new Party(Iso20022Text.clean(merchantName, CreditTransferInitiation.MAX_NAME, account), account),
                MERCHANTS_BANK,
                request.memo().map(memo -> Iso20022Text.clean(memo, InterbankTransfer.MAX_REMITTANCE, null)));
    }
}
