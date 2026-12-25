package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.IntDistribution;
import org.jetbrains.jetCheck.PropertyChecker;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/**
 * 10,000 random payments, written by the application, then damaged and rebuilt from their events.
 *
 * <p>The application also computes a row from its events, so comparing the two would not notice a
 * mistake in that computation. Each payment is therefore compared with {@link Expected} as well,
 * which knows what every change does to the columns and nothing about events.
 */
@Import(EventSourcedRebuildIT.Time.class)
class EventSourcedRebuildIT extends RefundTestBase {

    private static final int THREADS = 4;
    private static final int PAYMENTS_PER_THREAD = 2_500;
    private static final long AMOUNT = 1_000;
    private static final Instant START = Instant.parse("2026-11-01T12:00:00.000001Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {

        @Bean
        @Primary
        ClockPerThread clockPerThread() {
            return new ClockPerThread();
        }
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private ClockPerThread clock;

    private MerchantId merchant;
    private String entry;

    @BeforeEach
    void aMerchantWithAnEntryToPointTo() {
        AuthTestSupport.NewMerchant created = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        merchant = created.merchantId();
        entry = intents.require(merchant, confirmedIntent(created, 100, CurrencyCode.CAD)).captureEntryId();
    }

    @Test
    void tenThousandRandomPaymentsAreRebuiltFieldByField() throws Exception {
        Map<String, Expected> payments = new TreeMap<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(THREADS)) {
            List<Future<Map<String, Expected>>> parts = new ArrayList<>();
            for (int thread = 1; thread <= THREADS; thread++) {
                long seed = thread;
                parts.add(threads.submit(() -> randomPayments(seed)));
            }
            for (Future<Map<String, Expected>> part : parts) {
                payments.putAll(part.get());
            }
        }
        assertEquals(THREADS * PAYMENTS_PER_THREAD, payments.size());
        assertEquals(List.of("canceled", "dispute_lost", "disputed", "failed", "partially_refunded", "processing",
                        "refunded", "requires_payment_method", "succeeded"),
                payments.values().stream().map(payment -> payment.status).distinct().sorted().toList());
        assertEquals(List.of(), differences(payments), "the rows the application wrote");
        assertEquals(0, rebuild(), "nothing to report");

        int damaged = dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.STATUS, "processing")
                .set(PAYMENT_INTENTS.PM_BRAND, "damaged")
                .set(PAYMENT_INTENTS.PM_LAST4, "9999")
                .set(PAYMENT_INTENTS.PM_EXP_MONTH, 1)
                .set(PAYMENT_INTENTS.PM_EXP_YEAR, 2001)
                .set(PAYMENT_INTENTS.FAILURE_CODE, "damaged")
                .set(PAYMENT_INTENTS.REVIEW_STATUS, "pending")
                .set(PAYMENT_INTENTS.PROCESSOR_OUTCOME, "unknown")
                .set(PAYMENT_INTENTS.FEE_MINOR, 7L)
                .set(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR, 8L)
                .set(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR, 7L)
                .set(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE, "succeeded")
                .set(PAYMENT_INTENTS.CAPTURE_ENTRY_ID, (String) null)
                .set(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID, (String) null)
                .set(PAYMENT_INTENTS.VERSION, 99L)
                .set(PAYMENT_INTENTS.UPDATED_AT, OffsetDateTime.now(ZoneOffset.UTC))
                .where(PAYMENT_INTENTS.ID.in(payments.keySet()))
                .execute();
        assertEquals(payments.size(), damaged);
        assertEquals(1, rebuild(), "it reports the damage and leaves it");
        assertTrue(differences(payments).size() >= payments.size(), "without --write nothing is changed");

        assertEquals(0, rebuild("--write"));
        assertEquals(List.of(), differences(payments), "the rebuilt rows");
    }

    @Test
    void aPaymentWithoutEventsIsReportedAndLeftAlone() {
        dsl.insertInto(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.ID, "pi_" + UUID.randomUUID())
                .set(PAYMENT_INTENTS.MERCHANT_ID, merchant.value())
                .set(PAYMENT_INTENTS.AMOUNT_MINOR, 500L)
                .set(PAYMENT_INTENTS.CURRENCY, "CAD")
                .set(PAYMENT_INTENTS.STATUS, "canceled")
                .execute();

        assertEquals(1, rebuild("--write"));
        assertEquals(1, dsl.fetchCount(PAYMENT_INTENTS, PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value())
                .and(PAYMENT_INTENTS.STATUS.eq("canceled"))));
    }

    @Test
    void anUnknownArgumentChangesNothing() {
        assertEquals(2, EventSourcedRebuild.run(context, List.of("--wirte")));
    }

    private int rebuild(String... more) {
        List<String> arguments = new ArrayList<>(List.of(more));
        arguments.add("--merchant=" + merchant.value());
        return EventSourcedRebuild.run(context, arguments);
    }

    /** Each number picks one of the changes that are possible at that point. */
    private Map<String, Expected> randomPayments(long seed) {
        Map<String, Expected> payments = new TreeMap<>();
        PropertyChecker.customized()
                .withSeed(seed)
                .withIterationCount(PAYMENTS_PER_THREAD)
                .silent()
                .forAll(Generator.listsOf(IntDistribution.uniform(0, 12), Generator.integers(0, 10_000)), picks -> {
                    Expected payment = transactions.inTransaction(() -> randomPayment(picks));
                    payments.put(payment.id, payment);
                    return true;
                });
        return payments;
    }

    private Expected randomPayment(List<Integer> picks) {
        Expected payment = new Expected();
        for (int pick : picks) {
            List<Runnable> possible = payment.possibleChanges(pick);
            if (possible.isEmpty()) {
                break;
            }
            payment.at = payment.at.plusSeconds(1 + pick % 100);
            clock.set(payment.at);
            possible.get(pick % possible.size()).run();
        }
        return payment;
    }

    private List<String> differences(Map<String, Expected> payments) {
        List<String> differences = new ArrayList<>();
        for (Record row : dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.in(payments.keySet())).fetch()) {
            Map<String, Object> expected = payments.get(row.get(PAYMENT_INTENTS.ID)).columns();
            for (Field<?> column : PAYMENT_INTENTS.fields()) {
                assertTrue(expected.containsKey(column.getName()), "a column nobody checks: " + column.getName());
                Object stored = row.get(column) instanceof OffsetDateTime time ? time.toInstant() : row.get(column);
                if (!Objects.equals(stored, expected.get(column.getName()))) {
                    differences.add("%s %s: expected %s, the row has %s".formatted(row.get(PAYMENT_INTENTS.ID),
                            column.getName(), expected.get(column.getName()), stored));
                }
            }
        }
        return differences;
    }

    /** One payment as a plain set of columns, changed next to the real one. */
    private final class Expected {

        private final String id;
        private Instant at = START;
        private String status = "requires_payment_method";
        private boolean card;
        private String failureCode;
        private String review;
        private String outcome;
        private Long fee;
        private long captured;
        private long refunded;
        private final Map<String, Long> open = new LinkedHashMap<>();
        private String beforeDispute;
        private String capture;
        private String settlement;
        private long version;
        private Instant updatedAt = START;

        Expected() {
            clock.set(START);
            id = intents.create(merchant, AMOUNT, CurrencyCode.CAD, "random", Map.of("k", "v")).id();
        }

        List<Runnable> possibleChanges(int pick) {
            List<Runnable> changes = new ArrayList<>();
            boolean refundable = status.equals("succeeded") || status.equals("partially_refunded");
            if (status.equals("requires_payment_method")) {
                changes.add(this::confirm);
                changes.add(this::confirm);
                changes.add(this::confirm);
                changes.add(this::cancel);
            }
            if (status.equals("processing") && review == null && outcome == null) {
                changes.add(this::block);
                changes.add(this::hold);
            }
            if (status.equals("processing") && "pending".equals(review)) {
                changes.add(this::letThrough);
                changes.add(this::reject);
            }
            if (status.equals("processing") && !"pending".equals(review)) {
                changes.add(() -> approve(pick % 60));
                changes.add(() -> approve(pick % 60));
                changes.add(this::decline);
                changes.add(this::loseTheAnswer);
            }
            if (refundable && refunded < captured) {
                changes.add(() -> startRefund(pick % 3 == 0 ? captured - refunded : 1 + pick % (captured - refunded)));
            }
            if (!open.isEmpty()) {
                changes.add(this::finishRefund);
                changes.add(this::finishRefund);
                changes.add(this::declineRefund);
            }
            if (refundable) {
                changes.add(this::openDispute);
            }
            if (status.equals("disputed")) {
                changes.add(this::winDispute);
                changes.add(this::loseDispute);
            }
            if (capture != null && settlement == null) {
                changes.add(this::settle);
            }
            return changes;
        }

        private PaymentIntent read() {
            return intents.require(merchant, id);
        }

        private void changed() {
            version++;
            updatedAt = at;
        }

        private void confirm() {
            intents.confirm(read(), new PaymentConfirmations.ValidatedCard("visa", "4242", 12, 2099, "unused"), "test");
            status = "processing";
            card = true;
            changed();
        }

        private void cancel() {
            intents.cancel(merchant, id, null);
            status = "canceled";
            changed();
        }

        private void block() {
            intents.recordRiskFailure(read(), "risk_blocked", null);
            status = "failed";
            failureCode = "risk_blocked";
            changed();
        }

        private void hold() {
            intents.recordReview(read(), ReviewStatus.PENDING);
            review = "pending";
            changed();
        }

        private void letThrough() {
            intents.recordReview(read(), ReviewStatus.APPROVED);
            review = "approved";
            changed();
        }

        private void reject() {
            intents.recordRiskFailure(read(), "risk_rejected", ReviewStatus.REJECTED);
            status = "failed";
            review = "rejected";
            failureCode = "risk_rejected";
            changed();
        }

        private void approve(long feeMinor) {
            intents.recordChargeApproved(id, feeMinor, AMOUNT, entry, "api");
            status = "succeeded";
            outcome = "approved";
            fee = feeMinor;
            captured = AMOUNT;
            capture = entry;
            changed();
        }

        private void decline() {
            intents.recordChargeDeclined(id, "insufficient_funds", "api");
            status = "failed";
            outcome = "declined";
            failureCode = "insufficient_funds";
            changed();
        }

        private void loseTheAnswer() {
            intents.recordChargeUnknown(id);
            outcome = "unknown";
            changed();
        }

        private void startRefund(long amount) {
            String refund = "re_" + version;
            intents.reserveRefund(read(), refund, amount);
            open.put(refund, amount);
            refunded += amount;
            changed();
        }

        private void finishRefund() {
            String refund = open.keySet().iterator().next();
            intents.recordRefundSucceeded(id, refund);
            open.remove(refund);
            if (status.equals("disputed")) {
                beforeDispute = "partially_refunded";
            } else if (!status.equals("dispute_lost")) {
                status = refunded == captured && open.isEmpty() ? "refunded" : "partially_refunded";
            }
            changed();
        }

        private void declineRefund() {
            String refund = open.keySet().iterator().next();
            intents.releaseRefund(id, refund);
            refunded -= open.remove(refund);
            changed();
        }

        private void openDispute() {
            intents.recordDisputeOpened(id, "dsp_" + version, "test");
            beforeDispute = status;
            status = "disputed";
            changed();
        }

        private void winDispute() {
            intents.recordDisputeWon(id, "dsp", "test");
            status = beforeDispute.equals("partially_refunded") && refunded == captured && open.isEmpty()
                    ? "refunded"
                    : beforeDispute;
            changed();
        }

        private void loseDispute() {
            intents.recordDisputeLost(id, "dsp", "test");
            status = "dispute_lost";
            changed();
        }

        private void settle() {
            assertTrue(intents.recordSettled(id, entry));
            settlement = entry;
        }

        Map<String, Object> columns() {
            Map<String, Object> columns = new LinkedHashMap<>();
            columns.put("id", id);
            columns.put("merchant_id", merchant.value());
            columns.put("amount_minor", AMOUNT);
            columns.put("currency", "CAD");
            columns.put("status", status);
            columns.put("description", "random");
            columns.put("metadata", PaymentJson.toJsonb(Map.of("k", "v")));
            columns.put("pm_brand", card ? "visa" : null);
            columns.put("pm_last4", card ? "4242" : null);
            columns.put("pm_exp_month", card ? 12 : null);
            columns.put("pm_exp_year", card ? 2099 : null);
            columns.put("failure_code", failureCode);
            columns.put("review_status", review);
            columns.put("processor_outcome", outcome);
            columns.put("fee_minor", fee);
            columns.put("amount_captured_minor", captured);
            columns.put("amount_refunded_minor", refunded);
            columns.put("status_before_dispute", beforeDispute);
            columns.put("capture_entry_id", capture);
            columns.put("settlement_entry_id", settlement);
            columns.put("version", version);
            columns.put("created_at", START);
            columns.put("updated_at", updatedAt);
            return columns;
        }
    }

    /** Lets every thread run through its payments at its own time. */
    static final class ClockPerThread extends Clock {

        private final ThreadLocal<Instant> now = ThreadLocal.withInitial(() -> START);

        void set(Instant instant) {
            now.set(instant);
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
