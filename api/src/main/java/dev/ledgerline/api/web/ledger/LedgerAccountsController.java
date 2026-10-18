package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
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
 * The ledger accounts surface (FR-1.1, FR-1.4): create, list, get, and read the three balances of
 * an account, current or as of an instant (FR-1.7).
 *
 * <p>The API has no account {@code code} (the contract does not publish one), so the account name
 * doubles as its code: the schema's unique {@code (merchant_id, code, currency)} is what makes the
 * contract's "name is unique per merchant and currency" true, and a duplicate name is a
 * {@code 400 invalid_request}.
 */
@RestController
@RequestMapping("/v1/ledger/accounts")
public class LedgerAccountsController {

    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final CurrentMerchant currentMerchant;

    public LedgerAccountsController(MerchantLedgers ledgers, LedgerAccounts accounts, CurrentMerchant currentMerchant) {
        this.ledgers = ledgers;
        this.accounts = accounts;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/ledger/accounts}; 201 with the created account. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerAccountResponse create(@Valid @RequestBody CreateLedgerAccountRequest request) {
        MerchantId merchant = currentMerchant.require();
        Account account = ledgers.forMerchant(merchant).createAccount(new NewAccount(request.name(),
                request.type(), request.currency(), request.name(),
                request.overdraftLimitMinor() == null ? 0L : request.overdraftLimitMinor(),
                request.metadata() == null ? Map.of() : request.metadata()));
        return LedgerAccountResponse.from(account, merchant);
    }

    /** {@code GET /v1/ledger/accounts}; newest first, cursor-paged, filtered by currency and type. */
    @GetMapping
    public LedgerAccountListResponse list(@RequestParam(required = false) CurrencyCode currency,
            @RequestParam(required = false) AccountType type,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        Page<Account> page = accounts.list(merchant, Optional.ofNullable(currency), Optional.ofNullable(type),
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        List<LedgerAccountResponse> data = page.items().stream()
                .map(account -> LedgerAccountResponse.from(account, merchant))
                .toList();
        return new LedgerAccountListResponse(data, page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/ledger/accounts/{id}}; another merchant's account is a 404 (FR-1.22). */
    @GetMapping("/{id}")
    public LedgerAccountResponse get(@PathVariable String id) {
        MerchantId merchant = currentMerchant.require();
        return LedgerAccountResponse.from(requireAccount(merchant, id), merchant);
    }

    /** {@code GET /v1/ledger/accounts/{id}/balances}; current, or inclusive {@code as_of} (FR-1.7). */
    @GetMapping("/{id}/balances")
    public LedgerBalancesResponse balances(@PathVariable String id,
            @RequestParam(name = "as_of", required = false) Instant asOf) {
        MerchantId merchant = currentMerchant.require();
        Account account = requireAccount(merchant, id);
        LedgerService ledger = ledgers.forMerchant(merchant);
        Balances balances = asOf == null ? ledger.balances(account.id()) : ledger.balancesAsOf(account.id(), asOf);
        return LedgerBalancesResponse.from(account, balances);
    }

    private Account requireAccount(MerchantId merchant, String id) {
        AccountId accountId = new AccountId(id);
        return accounts.find(merchant, accountId)
                .orElseThrow(() -> new NotFoundException("No ledger account " + id + " for this merchant."));
    }

    /** The contract's {@code CreateAccountRequest}. */
    public record CreateLedgerAccountRequest(@NotNull AccountType type, @NotNull CurrencyCode currency,
            @NotBlank @Size(max = 100) String name, @Min(0) Long overdraftLimitMinor,
            Map<String, String> metadata) {
    }

    /** The contract's {@code AccountList}; {@code next_cursor} is null on the last page. */
    public record LedgerAccountListResponse(List<LedgerAccountResponse> data, String nextCursor) {
    }
}
