package dev.ledgerline.api.web.rails;

import dev.ledgerline.api.auth.AccountDirectory;
import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.iso20022.Pain001;
import dev.ledgerline.api.iso20022.PayoutMessages;
import dev.ledgerline.api.payouts.Payout;
import dev.ledgerline.api.payouts.Payouts;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/payouts/{id}/pain001}: the payout as an ISO 20022 payment instruction. */
@RestController
public class PayoutPain001Controller {

    private final Payouts payouts;
    private final AccountDirectory accounts;
    private final CurrentMerchant currentMerchant;

    public PayoutPain001Controller(Payouts payouts, AccountDirectory accounts, CurrentMerchant currentMerchant) {
        this.payouts = payouts;
        this.accounts = accounts;
        this.currentMerchant = currentMerchant;
    }

    /** Another merchant's payout is a 404, like the payout itself. */
    @GetMapping("/v1/payouts/{id}/pain001")
    public ResponseEntity<byte[]> pain001(@PathVariable String id) {
        MerchantId merchant = currentMerchant.require();
        Payout payout = payouts.find(merchant, id)
                .orElseThrow(() -> new NotFoundException("No payout " + id + " for this merchant."));
        byte[] message = Pain001.write(PayoutMessages.instruction(payout, accounts.merchant(merchant).name()));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_XML).body(message);
    }
}
