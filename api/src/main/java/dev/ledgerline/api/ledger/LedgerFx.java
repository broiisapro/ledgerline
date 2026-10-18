package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.FX_QUOTES;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.FxMath;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * FX quotes and conversions (FR-1.9). A quote locks the provider's rate for 60 seconds and stores
 * the HALF_EVEN target amount computed once by {@link FxMath}; a conversion posts one four-posting
 * FX_CONVERSION entry that balances per currency and consumes the quote through a conditional
 * update on {@code used_at}, so a quote can never be converted twice.
 *
 * <p>The entry moves the merchant's balance in the source currency down and in the target currency
 * up, with the merchant's {@code fx_position} account on the other side of each leg. The source
 * balance's available is checked explicitly (FR-1.6) and the entry is posted unguarded: the
 * {@code fx_position} accounts are bookkeeping whose available is meaningless, exactly like
 * {@code holds_contra} on the hold path.
 */
@Component
public class LedgerFx {

    /** Quotes are valid for 60 seconds on the injected clock (FR-1.9). */
    public static final Duration QUOTE_TTL = Duration.ofSeconds(60);

    private final DSLContext dsl;
    private final LedgerAccounts accounts;
    private final MerchantLedgers ledgers;
    private final FxRateProvider rates;
    private final IdGenerator ids;
    private final Clock clock;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;

    public LedgerFx(DSLContext dsl, LedgerAccounts accounts, MerchantLedgers ledgers, FxRateProvider rates,
            IdGenerator ids, Clock clock, ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.rates = Objects.requireNonNull(rates, "rates");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
    }

    /** Creates a quote: the provider's rate for the UTC business date, locked for 60 seconds. */
    public FxQuote createQuote(MerchantId merchant, CurrencyCode from, CurrencyCode to, long fromAmountMinor) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (from == to) {
            throw new IllegalArgumentException("an FX quote needs two different currencies");
        }
        return inCallerTransactionOrRetrying(() -> createQuoteOnce(merchant, from, to, fromAmountMinor));
    }

    /** One page of the merchant's quotes, newest first. */
    public Page<FxQuote> listQuotes(MerchantId merchant, Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = FX_QUOTES.MERCHANT_ID.eq(merchant.value());
        if (!cursor.isNone()) {
            FxQuote cursorQuote = find(merchant, new FxQuoteId(cursor.value()))
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(FX_QUOTES.CREATED_AT, FX_QUOTES.ID)
                    .lt(LedgerWriter.offsetDateTime(cursorQuote.createdAt()), cursorQuote.id().value()));
        }
        List<Record> rows = dsl.selectFrom(FX_QUOTES)
                .where(condition)
                .orderBy(FX_QUOTES.CREATED_AT.desc(), FX_QUOTES.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = rows.size() > limit;
        List<Record> page = hasMore ? rows.subList(0, limit) : rows;
        List<FxQuote> quotes = new ArrayList<>(page.size());
        for (Record row : page) {
            quotes.add(toQuote(row));
        }
        return hasMore ? Page.of(quotes, Cursor.of(quotes.getLast().id().value())) : Page.last(quotes);
    }

    /** One quote by id, scoped to the merchant. */
    public Optional<FxQuote> find(MerchantId merchant, FxQuoteId id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        Record row = dsl.selectFrom(FX_QUOTES)
                .where(FX_QUOTES.ID.eq(id.value()).and(FX_QUOTES.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        return row == null ? Optional.empty() : Optional.of(toQuote(row));
    }

    /** Converts a quote's amount: one FX_CONVERSION entry, and the quote is consumed once. */
    public JournalEntry convert(MerchantId merchant, FxQuoteId id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        return inCallerTransactionOrRetrying(() -> convertOnce(merchant, id));
    }

    private FxQuote createQuoteOnce(MerchantId merchant, CurrencyCode from, CurrencyCode to, long fromAmountMinor) {
        LocalDate businessDate = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        BigDecimal rate = rates.rate(from, to, businessDate);
        long toAmountMinor = FxMath.convert(fromAmountMinor, from, to, rate);
        if (toAmountMinor <= 0) {
            throw new IllegalArgumentException("the quoted amount rounds to zero " + to + " minor units");
        }
        Instant now = truncatedNow();
        FxQuoteId quoteId = new FxQuoteId(ids.next("fxq"));
        dsl.insertInto(FX_QUOTES)
                .set(FX_QUOTES.ID, quoteId.value())
                .set(FX_QUOTES.MERCHANT_ID, merchant.value())
                .set(FX_QUOTES.FROM_CURRENCY, from.name())
                .set(FX_QUOTES.TO_CURRENCY, to.name())
                .set(FX_QUOTES.FROM_AMOUNT_MINOR, fromAmountMinor)
                .set(FX_QUOTES.TO_AMOUNT_MINOR, toAmountMinor)
                .set(FX_QUOTES.RATE, rate)
                .set(FX_QUOTES.SOURCE, rates.source())
                .set(FX_QUOTES.EXPIRES_AT, LedgerWriter.offsetDateTime(now.plus(QUOTE_TTL)))
                .set(FX_QUOTES.CREATED_AT, LedgerWriter.offsetDateTime(now))
                .execute();
        return find(merchant, quoteId).orElseThrow();
    }

    private JournalEntry convertOnce(MerchantId merchant, FxQuoteId id) {
        FxQuote quote = find(merchant, id)
                .orElseThrow(() -> FxException.notFound("No FX quote " + id + " for this merchant."));
        if (quote.usedAt().isPresent()) {
            throw FxException.used(id);
        }
        if (!quote.expiresAt().isAfter(truncatedNow())) {
            throw FxException.expired(id);
        }

        Account fromBalance = accountFor(merchant, ChartOfAccounts.MERCHANT_BALANCE, quote.fromCurrency());
        Account fromPosition = accountFor(merchant, ChartOfAccounts.FX_POSITION, quote.fromCurrency());
        Account toPosition = accountFor(merchant, ChartOfAccounts.FX_POSITION, quote.toCurrency());
        Account toBalance = accountFor(merchant, ChartOfAccounts.MERCHANT_BALANCE, quote.toCurrency());

        // The source balance's available drops by the amount being converted out of it; the
        // fx_position accounts are bookkeeping, so the entry is posted unguarded and this is the
        // guard (a stale read becomes a version conflict and the retry re-checks).
        long availableAfter = ledgers.engineForMerchant(merchant).balances(fromBalance.id()).available()
                - quote.fromAmountMinor();
        if (availableAfter < -fromBalance.overdraftLimitMinor()) {
            throw FxException.rejected(RejectionCode.INSUFFICIENT_FUNDS, "conversion of "
                    + quote.fromAmountMinor() + " " + quote.fromCurrency() + " would take account "
                    + fromBalance.id() + " (" + fromBalance.code() + ") below its overdraft limit of "
                    + fromBalance.overdraftLimitMinor() + " " + quote.fromCurrency());
        }

        EntryRequest request = new EntryRequest(EntryType.FX_CONVERSION,
                "FX conversion " + quote.fromCurrency() + " to " + quote.toCurrency() + " at "
                        + quote.rate().toPlainString(),
                List.of(new PostingRequest(fromBalance.id(), quote.fromAmountMinor(), quote.fromCurrency(),
                                Layer.POSTED),
                        new PostingRequest(fromPosition.id(), -quote.fromAmountMinor(), quote.fromCurrency(),
                                Layer.POSTED),
                        new PostingRequest(toPosition.id(), quote.toAmountMinor(), quote.toCurrency(), Layer.POSTED),
                        new PostingRequest(toBalance.id(), -quote.toAmountMinor(), quote.toCurrency(), Layer.POSTED)),
                Optional.empty(),
                Map.of("quote_id", quote.id().value(), "from_currency", quote.fromCurrency().name(),
                        "to_currency", quote.toCurrency().name(), "rate", quote.rate().toPlainString()));
        JournalEntry entry = posted(ledgers.engineForMerchant(merchant).postWithoutFundsGuard(request));

        int updated = dsl.update(FX_QUOTES)
                .set(FX_QUOTES.USED_AT, LedgerWriter.offsetDateTime(truncatedNow()))
                .set(FX_QUOTES.CONVERSION_ENTRY_ID, entry.id().value())
                .where(FX_QUOTES.ID.eq(id.value())
                        .and(FX_QUOTES.MERCHANT_ID.eq(merchant.value()))
                        .and(FX_QUOTES.USED_AT.isNull()))
                .execute();
        if (updated == 0) {
            // the conditional update is the reuse backstop: another transaction consumed the quote
            // between the read above and here, and this transaction's entry rolls back with it
            throw FxException.used(id);
        }
        return entry;
    }

    private Account accountFor(MerchantId merchant, String code, CurrencyCode currency) {
        return accounts.findByCode(merchant, code, currency)
                .orElseThrow(() -> new IllegalStateException("merchant " + merchant + " has no " + code
                        + " account in " + currency));
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw FxException.rejected(rejected.code(), rejected.detail());
        }
        return ((PostResult.Posted) result).entry();
    }

    private <T> T inCallerTransactionOrRetrying(Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return work.get();
        }
        return retryPolicy.retry(() -> transactions.inTransaction(work));
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static FxQuote toQuote(Record row) {
        return new FxQuote(new FxQuoteId(row.get(FX_QUOTES.ID)),
                CurrencyCode.valueOf(row.get(FX_QUOTES.FROM_CURRENCY)),
                CurrencyCode.valueOf(row.get(FX_QUOTES.TO_CURRENCY)),
                row.get(FX_QUOTES.FROM_AMOUNT_MINOR),
                row.get(FX_QUOTES.TO_AMOUNT_MINOR),
                row.get(FX_QUOTES.RATE),
                row.get(FX_QUOTES.SOURCE),
                row.get(FX_QUOTES.EXPIRES_AT).toInstant(),
                LedgerWriter.instant(row.get(FX_QUOTES.USED_AT)),
                Optional.ofNullable(row.get(FX_QUOTES.CONVERSION_ENTRY_ID)).map(dev.ledgerline.core.EntryId::new),
                row.get(FX_QUOTES.CREATED_AT).toInstant());
    }
}
