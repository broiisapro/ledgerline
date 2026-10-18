package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/ledger/transfers} (FR-1.2): the two-posting convenience transfer, which is also
 * the operation the load test measures. Debit {@code from_account}, credit {@code to_account}, so
 * the transfer reads the way the contract's example does.
 */
@RestController
@RequestMapping("/v1/ledger/transfers")
public class LedgerTransfersController {

    private final MerchantLedgers ledgers;
    private final LedgerEntries entries;
    private final CurrentMerchant currentMerchant;

    public LedgerTransfersController(MerchantLedgers ledgers, LedgerEntries entries, CurrentMerchant currentMerchant) {
        this.ledgers = ledgers;
        this.entries = entries;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/ledger/transfers}; 201 with the stored TRANSFER entry. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public JournalEntryResponse transfer(@Valid @RequestBody CreateTransferRequest request) {
        MerchantId merchant = currentMerchant.require();
        EntryRequest entryRequest = new EntryRequest(EntryType.TRANSFER,
                request.description() == null ? "" : request.description(),
                List.of(new PostingRequest(new AccountId(request.fromAccount()), request.amountMinor(),
                                request.currency(), Layer.POSTED),
                        new PostingRequest(new AccountId(request.toAccount()), -request.amountMinor(),
                                request.currency(), Layer.POSTED)),
                java.util.Optional.empty(), Map.of());
        PostResult result = ledgers.forMerchant(merchant).post(entryRequest);
        LedgerRejections.raiseIfRejected(result);
        JournalEntry entry = ((PostResult.Posted) result).entry();
        return JournalEntryResponse.from(entry, merchant, entries.reversedBy(merchant, entry.id()));
    }

    /** The contract's {@code CreateTransferRequest}. */
    public record CreateTransferRequest(@NotNull String fromAccount, @NotNull String toAccount,
            @NotNull @Min(1) Long amountMinor, @NotNull CurrencyCode currency, @Size(max = 500) String description) {
    }
}
