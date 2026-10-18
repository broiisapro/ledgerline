package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.Hold;
import dev.ledgerline.api.ledger.HoldId;
import dev.ledgerline.api.ledger.HoldState;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.LedgerHolds;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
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
 * Holds (FR-1.5): place, list, get, release and capture. The hold's money is always in the
 * immutable journal; these endpoints move the mutable state and write the ENCUMBERED entries.
 */
@RestController
@RequestMapping("/v1/ledger/holds")
public class LedgerHoldsController {

    private final LedgerHolds holds;
    private final LedgerEntries entries;
    private final CurrentMerchant currentMerchant;

    public LedgerHoldsController(LedgerHolds holds, LedgerEntries entries, CurrentMerchant currentMerchant) {
        this.holds = holds;
        this.entries = entries;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/ledger/holds}; 201 with the placed hold. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public HoldResponse place(@Valid @RequestBody CreateHoldRequest request) {
        MerchantId merchant = currentMerchant.require();
        Hold hold = holds.place(merchant, new AccountId(request.accountId()), request.amountMinor(),
                request.currency(), Optional.ofNullable(request.expiresAt()), request.description());
        return HoldResponse.from(hold);
    }

    /** {@code GET /v1/ledger/holds}; newest first, cursor-paged, filtered by account and state. */
    @GetMapping
    public HoldListResponse list(@RequestParam(name = "account_id", required = false) String accountId,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        // the contract's hold state is lowercase; the enum names are not, so the wire value is
        // converted explicitly and an unknown one is a 400 like any other bad query parameter
        Page<Hold> page = holds.list(merchant, Optional.ofNullable(accountId).map(AccountId::new),
                Optional.ofNullable(state).map(HoldState::fromWire),
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new HoldListResponse(page.items().stream().map(HoldResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/ledger/holds/{id}}; another merchant's hold is a 404 (FR-1.22). */
    @GetMapping("/{id}")
    public HoldResponse get(@PathVariable String id) {
        return HoldResponse.from(requireHold(currentMerchant.require(), id));
    }

    /** {@code POST /v1/ledger/holds/{id}/release}; 200 with the released hold. */
    @PostMapping("/{id}/release")
    public HoldResponse release(@PathVariable String id,
            @RequestBody(required = false) ReleaseHoldRequest request) {
        MerchantId merchant = currentMerchant.require();
        Hold hold = holds.release(merchant, new HoldId(id), request == null ? null : request.reason());
        return HoldResponse.from(hold);
    }

    /** {@code POST /v1/ledger/holds/{id}/capture}; 200 with the hold and the POSTED entry. */
    @PostMapping("/{id}/capture")
    public HoldCaptureResponse capture(@PathVariable String id,
            @RequestBody(required = false) CaptureHoldRequest request) {
        MerchantId merchant = currentMerchant.require();
        LedgerHolds.HoldCaptureResult result = holds.capture(merchant, new HoldId(id),
                request == null ? null : request.amountMinor());
        return new HoldCaptureResponse(HoldResponse.from(result.hold()),
                JournalEntryResponse.from(result.entry(), merchant, entries.reversedBy(merchant, result.entry().id())));
    }

    private Hold requireHold(MerchantId merchant, String id) {
        HoldId holdId = new HoldId(id);
        return holds.find(merchant, holdId)
                .orElseThrow(() -> new NotFoundException("No hold " + id + " for this merchant."));
    }

    /** The contract's {@code CreateHoldRequest}. */
    public record CreateHoldRequest(@NotNull String accountId, @NotNull @Min(1) Long amountMinor,
            @NotNull CurrencyCode currency, Instant expiresAt, @Size(max = 500) String description) {
    }

    /** The contract's {@code ReleaseHoldRequest}; the body is optional. */
    public record ReleaseHoldRequest(@Size(max = 500) String reason) {
    }

    /** The contract's {@code CaptureHoldRequest}; the body is optional and defaults to the full hold. */
    public record CaptureHoldRequest(@Min(1) Long amountMinor) {
    }

    /** The contract's {@code HoldList}; {@code next_cursor} is null on the last page. */
    public record HoldListResponse(List<HoldResponse> data, String nextCursor) {
    }

    /** The contract's {@code HoldCaptureResult}. */
    public record HoldCaptureResponse(HoldResponse hold, JournalEntryResponse entry) {
    }
}
