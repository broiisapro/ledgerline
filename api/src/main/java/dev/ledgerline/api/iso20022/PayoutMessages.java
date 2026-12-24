package dev.ledgerline.api.iso20022;

import dev.ledgerline.api.iso20022.CreditTransferInitiation.Party;
import dev.ledgerline.api.payouts.Payout;
import dev.ledgerline.core.Money;

/**
 * Turns a payout into the instruction Ledgerline would send its bank. The message depends only on
 * the payout and the merchant's name, so exporting a payout again gives the same message.
 */
public final class PayoutMessages {

    /** The simulated company, account and bank that payouts are paid from. */
    static final Party LEDGERLINE = new Party("Ledgerline", "LEDGERLINE-PAYOUTS");
    static final String LEDGERLINE_BANK = "LEDGERLINE-SIMULATED-BANK";

    private PayoutMessages() {
    }

    public static CreditTransferInitiation instruction(Payout payout, String merchantName) {
        // the simulated bank knows a merchant's account by the merchant id
        String account = payout.merchantId().value();
        return new CreditTransferInitiation(payout.id(), payout.createdAt(), payout.payoutDate(), LEDGERLINE,
                LEDGERLINE_BANK,
                new Party(Iso20022Text.clean(merchantName, CreditTransferInitiation.MAX_NAME, account), account),
                payout.id(), Money.of(payout.amountMinor(), payout.currency()));
    }
}
