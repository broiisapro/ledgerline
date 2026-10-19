package dev.ledgerline.api.payouts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The daily payout run of FR-1.16 (issue #92): a {@code daily} merchant whose UTC time the injected
 * clock has reached is paid out once per currency, a second run in the same UTC day creates nothing
 * (the unique index), and a {@code manual} merchant is never touched. The scheduler is driven by
 * hand here; the worker only wakes it up on its own tick.
 */
class PayoutSchedulerIT extends PostgresIT {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private PayoutScheduler scheduler;

    @Autowired
    private Clock clock;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
        fund(merchant, 30_000);
    }

    @Test
    void aDailyMerchantIsPaidOutOnceWhenItsUtcTimeArrives() {
        LocalTime dueHour = LocalTime.ofInstant(clock.instant(), ZoneOffset.UTC).withMinute(0).withSecond(0)
                .withNano(0);
        setSchedule(merchant, "daily", dueHour);

        scheduler.runDue();
        assertEquals(1, payoutsOf(merchant), "one payout for the day");
        assertEquals(1, holdsOf(merchant), "one hold for the day");
        assertEquals(30_000L, jdbc.queryForObject(
                "select amount_minor from payouts where merchant_id = ?", Long.class,
                merchant.merchantId().value()));

        scheduler.runDue();
        assertEquals(1, payoutsOf(merchant), "a second run the same day creates nothing");
    }

    @Test
    void aManualMerchantIsNeverPaidOutByTheScheduler() {
        setSchedule(merchant, "manual", null);

        scheduler.runDue();

        assertEquals(0, payoutsOf(merchant), "manual means manual");
        assertEquals(0, holdsOf(merchant));
    }

    @Test
    void aDailyMerchantWhoseHourHasNotArrivedYetWaits() {
        LocalTime now = LocalTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        // between 23:00 and midnight no later UTC hour exists, so the case cannot be built
        org.junit.jupiter.api.Assumptions.assumeTrue(now.getHour() < 23, "run before 23:00 UTC");
        setSchedule(merchant, "daily", now.plusHours(1).withMinute(0).withSecond(0).withNano(0));

        scheduler.runDue();

        assertEquals(0, payoutsOf(merchant), "the UTC hour has not arrived");
    }

    private void setSchedule(AuthTestSupport.NewMerchant forMerchant, String mode, LocalTime hourUtc) {
        jdbc.update("insert into payout_schedules (merchant_id, mode, time_utc, updated_at) values (?, ?, ?, now()) "
                        + "on conflict (merchant_id) do update set mode = excluded.mode, "
                        + "time_utc = excluded.time_utc, updated_at = now()",
                forMerchant.merchantId().value(), mode,
                hourUtc == null ? null : java.sql.Time.valueOf(hourUtc));
    }

    private void fund(AuthTestSupport.NewMerchant forMerchant, long amountMinor) {
        Account source = accounts.findByCode(forMerchant.merchantId(), "reserve", CurrencyCode.CAD)
                .orElseGet(() -> ledgers.forMerchant(forMerchant.merchantId()).createAccount(new NewAccount(
                        "reserve", AccountType.ASSET, CurrencyCode.CAD, "reserve")));
        Account balance = accounts.findByCode(forMerchant.merchantId(), Payouts.MERCHANT_BALANCE_CODE, CurrencyCode.CAD)
                .orElseThrow();
        org.junit.jupiter.api.Assertions.assertTrue(
                ledgers.forMerchant(forMerchant.merchantId()).post(new EntryRequest(EntryType.OPENING, "fund", List.of(
                        new PostingRequest(source.id(), amountMinor, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(balance.id(), -amountMinor, CurrencyCode.CAD, Layer.POSTED))))
                        instanceof dev.ledgerline.core.PostResult.Posted,
                "test funding must post");
    }

    private int payoutsOf(AuthTestSupport.NewMerchant forMerchant) {
        Integer value = jdbc.queryForObject("select count(*) from payouts where merchant_id = ?", Integer.class,
                forMerchant.merchantId().value());
        return value == null ? 0 : value;
    }

    private int holdsOf(AuthTestSupport.NewMerchant forMerchant) {
        Integer value = jdbc.queryForObject("select count(*) from holds where merchant_id = ?", Integer.class,
                forMerchant.merchantId().value());
        return value == null ? 0 : value;
    }
}
