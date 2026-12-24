package dev.ledgerline.api.rails;

import static dev.ledgerline.db.jooq.Tables.MONEY_REQUESTS;

import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.rails.RailClient.RailStatus;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The money requests in the database: storing them, reading them, and applying what the rail says
 * happened. Nothing here talks to the rail; {@link MoneyRequestRail} does.
 *
 * <p>{@link #apply} locks the row and does nothing to a request that is already final, so the same
 * outcome can arrive from the worker, a cancel and a repeated answer and still be booked once.
 */
@Component
public class MoneyRequests {

    /** What the bank still owes the merchant for accepted requests; settlement clears it. */
    static final String RAIL_CLEARING = "rail_clearing";
    private static final String MERCHANT_BALANCE = "merchant_balance";

    private static final int MAX_HANDLE = 254;
    private static final int MAX_MEMO = 140;
    /** A bank message carries at most 18 digits. */
    private static final long MAX_AMOUNT_MINOR = 999_999_999_999_999_999L;
    /** The last moment RFC 3339, with its four-digit years, can write. */
    private static final Instant MAX_EXPIRY = Instant.parse("9999-12-31T23:59:59Z");

    private static final Logger LOG = LoggerFactory.getLogger(MoneyRequests.class);

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final EventPublisher events;

    public MoneyRequests(DSLContext dsl, IdGenerator ids, Clock clock, MerchantLedgers ledgers,
            LedgerAccounts accounts, EventPublisher events) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.events = Objects.requireNonNull(events, "events");
    }

    /** What a merchant asks for; checked by {@link #create}. */
    public record NewMoneyRequest(String payerHandle, Long amountMinor, String currency, String memo,
                                  Instant expiresAt) {
    }

    /** Stores the request and its event in the caller's transaction. It isn't on the rail yet. */
    @Transactional(propagation = Propagation.MANDATORY)
    public MoneyRequest create(MerchantId merchant, NewMoneyRequest request) {
        Instant now = now();
        Instant expiresAt = validExpiry(request.expiresAt(), now);
        String id = ids.next("mr");
        dsl.insertInto(MONEY_REQUESTS)
                .set(MONEY_REQUESTS.ID, id)
                .set(MONEY_REQUESTS.MERCHANT_ID, merchant.value())
                .set(MONEY_REQUESTS.PAYER_HANDLE, validHandle(request.payerHandle()))
                .set(MONEY_REQUESTS.AMOUNT_MINOR, validAmount(request.amountMinor()))
                .set(MONEY_REQUESTS.CURRENCY, validCurrency(request.currency()))
                .set(MONEY_REQUESTS.MEMO, validMemo(request.memo()))
                .set(MONEY_REQUESTS.STATUS, MoneyRequestStatus.REQUESTED.wireName())
                .set(MONEY_REQUESTS.EXPIRES_AT, utc(expiresAt))
                .set(MONEY_REQUESTS.CREATED_AT, utc(now))
                .set(MONEY_REQUESTS.UPDATED_AT, utc(now))
                .execute();
        MoneyRequest created = require(merchant, id);
        publish("money_request.created", created, now);
        return created;
    }

    /** Another merchant's request is not found. */
    public MoneyRequest require(MerchantId merchant, String id) {
        return dsl.selectFrom(MONEY_REQUESTS)
                .where(MONEY_REQUESTS.ID.eq(id).and(MONEY_REQUESTS.MERCHANT_ID.eq(merchant.value())))
                .fetchOptional(MoneyRequests::toMoneyRequest)
                .orElseThrow(() -> new NotFoundException("No money request " + id + " for this merchant."));
    }

    /** One page of the merchant's requests, newest first. */
    public Page<MoneyRequest> list(MerchantId merchant, Optional<MoneyRequestStatus> status, Cursor cursor,
            int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = MONEY_REQUESTS.MERCHANT_ID.eq(merchant.value());
        if (status.isPresent()) {
            condition = condition.and(MONEY_REQUESTS.STATUS.eq(status.get().wireName()));
        }
        if (!cursor.isNone()) {
            MoneyRequest last = dsl.selectFrom(MONEY_REQUESTS)
                    .where(MONEY_REQUESTS.ID.eq(cursor.value())
                            .and(MONEY_REQUESTS.MERCHANT_ID.eq(merchant.value())))
                    .fetchOptional(MoneyRequests::toMoneyRequest)
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(MONEY_REQUESTS.CREATED_AT, MONEY_REQUESTS.ID)
                    .lt(utc(last.createdAt()), last.id()));
        }
        List<MoneyRequest> rows = dsl.selectFrom(MONEY_REQUESTS)
                .where(condition)
                .orderBy(MONEY_REQUESTS.CREATED_AT.desc(), MONEY_REQUESTS.ID.desc())
                .limit(limit + 1)
                .fetch(MoneyRequests::toMoneyRequest);
        if (rows.size() <= limit) {
            return Page.last(rows);
        }
        List<MoneyRequest> page = List.copyOf(rows.subList(0, limit));
        return Page.of(page, Cursor.of(page.getLast().id()));
    }

    /** The oldest open requests of every merchant that come after {@code last}, or the oldest of all. */
    List<MoneyRequest> open(Optional<MoneyRequest> last, int limit) {
        Condition condition = MONEY_REQUESTS.STATUS.eq(MoneyRequestStatus.REQUESTED.wireName());
        if (last.isPresent()) {
            condition = condition.and(DSL.row(MONEY_REQUESTS.CREATED_AT, MONEY_REQUESTS.ID)
                    .gt(utc(last.get().createdAt()), last.get().id()));
        }
        return dsl.selectFrom(MONEY_REQUESTS)
                .where(condition)
                .orderBy(MONEY_REQUESTS.CREATED_AT.asc(), MONEY_REQUESTS.ID.asc())
                .limit(limit)
                .fetch(MoneyRequests::toMoneyRequest);
    }

    /** Those of the given requests that are still open; unknown ids are ignored. */
    List<MoneyRequest> openAmong(Collection<String> ids) {
        return dsl.selectFrom(MONEY_REQUESTS)
                .where(MONEY_REQUESTS.ID.in(ids)
                        .and(MONEY_REQUESTS.STATUS.eq(MoneyRequestStatus.REQUESTED.wireName())))
                .fetch(MoneyRequests::toMoneyRequest);
    }

    /** {@link #apply} in a transaction of its own. */
    MoneyRequest applyNow(String id, RailStatus answer) {
        return ledgers.inRetryingTransaction(() -> apply(id, answer));
    }

    /**
     * Brings the request in line with the rail's answer: the status, the event, and for an accepted
     * request the pending entry that credits the merchant, all in the caller's transaction. A request
     * that is already final stays as it is.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public MoneyRequest apply(String id, RailStatus answer) {
        MoneyRequest current = dsl.selectFrom(MONEY_REQUESTS)
                .where(MONEY_REQUESTS.ID.eq(id))
                .forUpdate()
                .fetchOptional(MoneyRequests::toMoneyRequest)
                .orElseThrow(() -> new IllegalStateException("no money request " + id));
        MoneyRequestAction action = switch (answer.state()) {
            case REQUESTED -> null;
            case ACCEPTED -> MoneyRequestAction.ACCEPT;
            case DECLINED -> MoneyRequestAction.DECLINE;
            case EXPIRED -> MoneyRequestAction.EXPIRE;
            case CANCELLED -> MoneyRequestAction.CANCEL;
        };
        Instant now = now();
        String railRef = answer.railRef() == null ? current.railRef().orElse(null) : answer.railRef();
        if (action == null) {
            if (current.status().terminal() || Objects.equals(railRef, current.railRef().orElse(null))) {
                return current;
            }
            dsl.update(MONEY_REQUESTS)
                    .set(MONEY_REQUESTS.RAIL_REF, railRef)
                    .set(MONEY_REQUESTS.UPDATED_AT, utc(now))
                    .where(MONEY_REQUESTS.ID.eq(id))
                    .execute();
            return byId(id);
        }
        Optional<MoneyRequestStatus> next = MoneyRequestStateMachine.next(current.status(), action);
        if (next.isEmpty()) {
            if (!current.status().name().equals(answer.state().name())) {
                LOG.warn("money request {} is {} here but {} on the rail", id, current.status().wireName(),
                        answer.state());
            }
            return current;
        }
        String entryId = action == MoneyRequestAction.ACCEPT ? postAcceptance(current) : null;
        dsl.update(MONEY_REQUESTS)
                .set(MONEY_REQUESTS.STATUS, next.get().wireName())
                .set(MONEY_REQUESTS.DECLINE_CODE, answer.declineCode())
                .set(MONEY_REQUESTS.RAIL_REF, railRef)
                .set(MONEY_REQUESTS.ENTRY_ID, entryId)
                .set(MONEY_REQUESTS.RESOLVED_AT, utc(answer.resolvedAt().truncatedTo(ChronoUnit.MICROS)))
                .set(MONEY_REQUESTS.UPDATED_AT, utc(now))
                .where(MONEY_REQUESTS.ID.eq(id))
                .execute();
        MoneyRequest resolved = byId(id);
        // the merchant cancels a request itself, so there is no event for it
        if (action != MoneyRequestAction.CANCEL) {
            publish("money_request." + resolved.status().wireName(), resolved, now);
        }
        return resolved;
    }

    /** Dr {@code rail_clearing} / Cr {@code merchant_balance}, pending until the rail settles. */
    private String postAcceptance(MoneyRequest request) {
        LedgerService ledger = ledgers.forMerchant(request.merchantId());
        Account clearing = account(ledger, request, RAIL_CLEARING, AccountType.ASSET);
        Account balance = account(ledger, request, MERCHANT_BALANCE, AccountType.LIABILITY);
        PostResult result = ledger.post(new EntryRequest(EntryType.TRANSFER, "Money request " + request.id(),
                List.of(new PostingRequest(clearing.id(), request.amountMinor(), request.currency(), Layer.PENDING),
                        new PostingRequest(balance.id(), -request.amountMinor(), request.currency(),
                                Layer.PENDING)),
                Optional.empty(), Map.of("money_request_id", request.id())));
        return switch (result) {
            case PostResult.Posted posted -> posted.entry().id().value();
            case PostResult.Rejected rejected -> throw new IllegalStateException("the entry of money request "
                    + request.id() + " was rejected with " + rejected.code() + ": " + rejected.detail());
        };
    }

    /**
     * The merchant's account, created the first time it is needed. The lock makes two requests that
     * need it at the same moment take turns.
     */
    private Account account(LedgerService ledger, MoneyRequest request, String code, AccountType type) {
        MerchantId merchant = request.merchantId();
        CurrencyCode currency = request.currency();
        return accounts.findByCode(merchant, code, currency).orElseGet(() -> {
            dsl.execute("select pg_advisory_xact_lock(hashtextextended(?::text, 0))",
                    "account:" + merchant.value() + ":" + code + ":" + currency);
            return accounts.findByCode(merchant, code, currency)
                    .orElseGet(() -> ledger.createAccount(new NewAccount(code, type, currency, code, 0L, Map.of())));
        });
    }

    private void publish(String type, MoneyRequest request, Instant at) {
        events.publish(new DomainEvent(type, "money_request", request.id(), request.merchantId(),
                request.representation(), at));
    }

    private MoneyRequest byId(String id) {
        return toMoneyRequest(dsl.selectFrom(MONEY_REQUESTS).where(MONEY_REQUESTS.ID.eq(id)).fetchSingle());
    }

    private static String validHandle(String handle) {
        if (handle == null || handle.isBlank() || length(handle) > MAX_HANDLE) {
            throw MoneyRequestException.invalidRequest("payer_handle must have 1 to " + MAX_HANDLE + " characters");
        }
        if (handle.codePoints().anyMatch(Character::isISOControl) || !storable(handle)) {
            throw MoneyRequestException.invalidRequest("payer_handle has a character that isn't allowed");
        }
        return handle;
    }

    private static String validMemo(String memo) {
        if (memo != null && length(memo) > MAX_MEMO) {
            throw MoneyRequestException.invalidRequest("memo must have at most " + MAX_MEMO + " characters");
        }
        if (memo != null && !storable(memo)) {
            throw MoneyRequestException.invalidRequest("memo has a character that isn't allowed");
        }
        return memo;
    }

    private static long validAmount(Long amountMinor) {
        if (amountMinor == null || amountMinor < 1 || amountMinor > MAX_AMOUNT_MINOR) {
            throw MoneyRequestException.invalidRequest("amount_minor must be between 1 and " + MAX_AMOUNT_MINOR);
        }
        return amountMinor;
    }

    private static String validCurrency(String currency) {
        if (!CurrencyCode.CAD.name().equals(currency)) {
            throw MoneyRequestException.invalidRequest("currency must be CAD, the only one the rail carries");
        }
        return currency;
    }

    private static Instant validExpiry(Instant expiresAt, Instant now) {
        if (expiresAt == null) {
            throw MoneyRequestException.invalidRequest("expires_at is required");
        }
        if (expiresAt.isAfter(MAX_EXPIRY) || !expiresAt.truncatedTo(ChronoUnit.MICROS).isAfter(now)) {
            throw MoneyRequestException.invalidRequest("expires_at must be in the future, up to the year 9999");
        }
        return expiresAt.truncatedTo(ChronoUnit.MICROS);
    }

    /** The database can store neither a zero character nor half of a surrogate pair. */
    private static boolean storable(String text) {
        return text.codePoints().noneMatch(point -> point == 0 || Character.getType(point) == Character.SURROGATE);
    }

    /** Whole characters, as the contract counts them. */
    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static MoneyRequest toMoneyRequest(Record row) {
        return new MoneyRequest(row.get(MONEY_REQUESTS.ID), new MerchantId(row.get(MONEY_REQUESTS.MERCHANT_ID)),
                row.get(MONEY_REQUESTS.PAYER_HANDLE), row.get(MONEY_REQUESTS.AMOUNT_MINOR),
                CurrencyCode.valueOf(row.get(MONEY_REQUESTS.CURRENCY)),
                Optional.ofNullable(row.get(MONEY_REQUESTS.MEMO)),
                MoneyRequestStatus.fromWire(row.get(MONEY_REQUESTS.STATUS)).orElseThrow(),
                Optional.ofNullable(row.get(MONEY_REQUESTS.DECLINE_CODE)),
                Optional.ofNullable(row.get(MONEY_REQUESTS.RAIL_REF)),
                Optional.ofNullable(row.get(MONEY_REQUESTS.ENTRY_ID)),
                Optional.ofNullable(row.get(MONEY_REQUESTS.POSTED_ENTRY_ID)),
                row.get(MONEY_REQUESTS.EXPIRES_AT).toInstant(),
                Optional.ofNullable(row.get(MONEY_REQUESTS.RESOLVED_AT)).map(OffsetDateTime::toInstant),
                row.get(MONEY_REQUESTS.CREATED_AT).toInstant(), row.get(MONEY_REQUESTS.UPDATED_AT).toInstant());
    }
}
