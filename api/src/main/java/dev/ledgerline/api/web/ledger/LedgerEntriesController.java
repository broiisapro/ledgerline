package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The journal entries surface (FR-1.2, FR-1.3): post one entry, list entries with every filter,
 * fetch one entry, and reverse it.
 *
 * <p>The mutating operations run inside the idempotency filter's transaction (decision K12); the
 * service joins it, so the entry and the stored idempotent response commit together.
 */
@RestController
@RequestMapping("/v1/ledger/entries")
public class LedgerEntriesController {

    private final MerchantLedgers ledgers;
    private final LedgerEntries entries;
    private final CurrentMerchant currentMerchant;

    public LedgerEntriesController(MerchantLedgers ledgers, LedgerEntries entries, CurrentMerchant currentMerchant) {
        this.ledgers = ledgers;
        this.entries = entries;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/ledger/entries}; 201 with the stored entry. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public JournalEntryResponse post(@Valid @RequestBody CreateJournalEntryRequest request) {
        MerchantId merchant = currentMerchant.require();
        EntryRequest entryRequest = new EntryRequest(request.type(),
                request.description() == null ? "" : request.description(),
                request.postings().stream()
                        .map(posting -> new PostingRequest(new AccountId(posting.accountId()),
                                posting.amountMinor(), posting.currency(), posting.layer()))
                        .toList(),
                Optional.empty(),
                request.metadata() == null ? Map.of() : request.metadata());
        PostResult result = ledgers.forMerchant(merchant).post(entryRequest);
        LedgerRejections.raiseIfRejected(result);
        return response(merchant, posted(result));
    }

    /** {@code GET /v1/ledger/entries}; newest first, cursor-paged, filtered like {@link EntryQuery}. */
    @GetMapping
    public JournalEntryListResponse list(@RequestParam(name = "account_id", required = false) String accountId,
            @RequestParam(required = false) EntryType type,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        EntryQuery query = new EntryQuery(Optional.ofNullable(accountId).map(AccountId::new),
                Optional.ofNullable(type), Optional.empty(), Optional.ofNullable(from), Optional.ofNullable(to),
                Optional.empty(), limit);
        Page<JournalEntry> page = ledgers.forMerchant(merchant).entries(query,
                cursor == null ? Cursor.NONE : Cursor.of(cursor));
        Map<EntryId, EntryId> reversedBy = entries.reversedBy(merchant,
                page.items().stream().map(JournalEntry::id).toList());
        List<JournalEntryResponse> data = page.items().stream()
                .map(entry -> JournalEntryResponse.from(entry, merchant,
                        Optional.ofNullable(reversedBy.get(entry.id()))))
                .toList();
        return new JournalEntryListResponse(data, page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/ledger/entries/{id}}; another merchant's entry is a 404 (FR-1.22). */
    @GetMapping("/{id}")
    public JournalEntryResponse get(@PathVariable String id) {
        MerchantId merchant = currentMerchant.require();
        return response(merchant, requireEntry(merchant, id));
    }

    /** {@code POST /v1/ledger/entries/{id}/reverse}; 201 with the reversal entry. */
    @PostMapping("/{id}/reverse")
    @ResponseStatus(HttpStatus.CREATED)
    public JournalEntryResponse reverse(@PathVariable String id, @Valid @RequestBody ReverseJournalEntryRequest request) {
        MerchantId merchant = currentMerchant.require();
        EntryId entryId = new EntryId(id);
        requireEntry(merchant, id);
        PostResult result = ledgers.forMerchant(merchant).reverse(entryId, request.reason());
        LedgerRejections.raiseIfRejected(result);
        return response(merchant, posted(result));
    }

    private JournalEntry requireEntry(MerchantId merchant, String id) {
        EntryId entryId = new EntryId(id);
        return entries.find(merchant, entryId)
                .orElseThrow(() -> new NotFoundException("No journal entry " + id + " for this merchant."));
    }

    private JournalEntryResponse response(MerchantId merchant, JournalEntry entry) {
        return JournalEntryResponse.from(entry, merchant, entries.reversedBy(merchant, entry.id()));
    }

    private static JournalEntry posted(PostResult result) {
        return ((PostResult.Posted) result).entry();
    }

    /** The contract's {@code CreateJournalEntryRequest}. */
    public record CreateJournalEntryRequest(@NotNull EntryType type, @Size(max = 500) String description,
            @NotNull @Size(min = 2, max = 100) List<@Valid PostingRequestDto> postings,
            Map<String, String> metadata) {
    }

    /** The contract's {@code PostingRequest}; the id arrives as a string and is shape-checked here. */
    public record PostingRequestDto(@NotNull String accountId, @NotNull Long amountMinor,
            @NotNull CurrencyCode currency, @NotNull Layer layer) {
    }

    /** The contract's {@code ReverseJournalEntryRequest}. */
    public record ReverseJournalEntryRequest(@NotBlank @Size(max = 500) String reason) {
    }

    /** The contract's {@code JournalEntryList}; {@code next_cursor} is null on the last page. */
    public record JournalEntryListResponse(List<JournalEntryResponse> data, String nextCursor) {
    }
}
