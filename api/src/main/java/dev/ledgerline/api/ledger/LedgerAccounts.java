package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.ACCOUNTS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * The account read side of the API: finding and listing a merchant's accounts, which the frozen
 * {@code LedgerService} port does not cover (it owns money movement, not chart browsing). Reads
 * only; accounts are created through the port.
 *
 * <p>Every query is merchant-scoped, so another merchant's account simply does not exist here
 * (decision K10). Listing is newest first with the same opaque id cursor as entries.
 */
@Component
public class LedgerAccounts {

    private final DSLContext dsl;

    public LedgerAccounts(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    /** One account by id, scoped to the merchant. */
    public Optional<Account> find(MerchantId merchant, AccountId id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        return findRow(ACCOUNTS.ID.eq(id.value()).and(ACCOUNTS.MERCHANT_ID.eq(merchant.value())));
    }

    /** One account by its code and currency, which is how the chart of accounts stays idempotent. */
    public Optional<Account> findByCode(MerchantId merchant, String code, CurrencyCode currency) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(currency, "currency");
        return findRow(ACCOUNTS.CODE.eq(code)
                .and(ACCOUNTS.CURRENCY.eq(currency.name()))
                .and(ACCOUNTS.MERCHANT_ID.eq(merchant.value())));
    }

    /** One page of the merchant's accounts, newest first, filtered by currency and type. */
    public Page<Account> list(MerchantId merchant, Optional<CurrencyCode> currency, Optional<AccountType> type,
                              Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = ACCOUNTS.MERCHANT_ID.eq(merchant.value());
        if (currency.isPresent()) {
            condition = condition.and(ACCOUNTS.CURRENCY.eq(currency.get().name()));
        }
        if (type.isPresent()) {
            condition = condition.and(ACCOUNTS.TYPE.eq(type.get().name()));
        }
        if (!cursor.isNone()) {
            Account cursorAccount = find(merchant, new AccountId(cursor.value()))
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(ACCOUNTS.CREATED_AT, ACCOUNTS.ID)
                    .lt(LedgerWriter.offsetDateTime(cursorAccount.createdAt()), cursorAccount.id().value()));
        }
        List<Record> rows = dsl.selectFrom(ACCOUNTS)
                .where(condition)
                .orderBy(ACCOUNTS.CREATED_AT.desc(), ACCOUNTS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = rows.size() > limit;
        List<Record> page = hasMore ? rows.subList(0, limit) : rows;
        List<Account> accounts = new ArrayList<>(page.size());
        for (Record row : page) {
            accounts.add(toAccount(row));
        }
        return hasMore
                ? Page.of(accounts, Cursor.of(accounts.getLast().id().value()))
                : Page.last(accounts);
    }

    private Optional<Account> findRow(Condition condition) {
        Record row = dsl.selectFrom(ACCOUNTS).where(condition).fetchOne();
        return row == null ? Optional.empty() : Optional.of(toAccount(row));
    }

    private static Account toAccount(Record row) {
        return new Account(new AccountId(row.get(ACCOUNTS.ID)), row.get(ACCOUNTS.CODE),
                AccountType.valueOf(row.get(ACCOUNTS.TYPE)), CurrencyCode.valueOf(row.get(ACCOUNTS.CURRENCY)),
                row.get(ACCOUNTS.NAME), row.get(ACCOUNTS.OVERDRAFT_LIMIT_MINOR),
                LedgerJson.fromJsonb(row.get(ACCOUNTS.METADATA)),
                row.get(ACCOUNTS.CREATED_AT).toInstant());
    }
}
