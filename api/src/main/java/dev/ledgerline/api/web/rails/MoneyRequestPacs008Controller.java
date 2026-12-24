package dev.ledgerline.api.web.rails;

import dev.ledgerline.api.auth.AccountDirectory;
import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.iso20022.MoneyRequestMessages;
import dev.ledgerline.api.iso20022.Pacs008;
import dev.ledgerline.api.rails.MoneyRequest;
import dev.ledgerline.api.rails.MoneyRequestException;
import dev.ledgerline.api.rails.MoneyRequestStatus;
import dev.ledgerline.api.rails.MoneyRequests;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/money_requests/{id}/pacs008}: the payment behind an accepted request, as an ISO 20022 transfer. */
@RestController
public class MoneyRequestPacs008Controller {

    private final MoneyRequests requests;
    private final AccountDirectory accounts;
    private final CurrentMerchant currentMerchant;

    public MoneyRequestPacs008Controller(MoneyRequests requests, AccountDirectory accounts,
            CurrentMerchant currentMerchant) {
        this.requests = requests;
        this.accounts = accounts;
        this.currentMerchant = currentMerchant;
    }

    @GetMapping("/v1/money_requests/{id}/pacs008")
    public ResponseEntity<byte[]> pacs008(@PathVariable String id) {
        MerchantId merchant = currentMerchant.require();
        MoneyRequest request = requests.require(merchant, id);
        if (request.status() != MoneyRequestStatus.ACCEPTED) {
            throw MoneyRequestException.noTransferIn(request.status());
        }
        byte[] message = Pacs008.write(
                MoneyRequestMessages.transfer(request, accounts.merchant(merchant).name()));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_XML).body(message);
    }
}
