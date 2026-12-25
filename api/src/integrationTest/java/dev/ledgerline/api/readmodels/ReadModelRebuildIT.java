package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.CONSUMER_DEDUPE;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentConfirmations;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.streaming.OutboxLog;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import dev.ledgerline.core.CurrencyCode;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/** A rebuild starts at the first message and ends with the rows that were there before. */
class ReadModelRebuildIT extends PostgresIT {

    @Autowired
    private ApplicationContext context;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private WebhookEnvelopeRenderer envelopes;
    @Autowired
    private Clock clock;
    @Autowired
    private List<ReadModel> models;
    @Autowired
    private PaymentIntents intents;
    @Autowired
    private PaymentConfirmations confirmations;
    @Autowired
    private MerchantLedgers ledgers;

    private OutboxLog log;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void readModelsThatHaveCaughtUp() {
        log = new OutboxLog(dsl, envelopes, transactions, clock);
        merchant = AuthTestSupport.from(context).newMerchant();
        for (ReadModel model : models) {
            OutboxLog.rewind(dsl, model.consumer());
            model.clear();
        }
        pay(4_000);
        pay(2_500);
        models.forEach(log::deliverTo);
    }

    @Test
    void everyReadModelGetsIdenticalRows() {
        ReadModelRebuild rebuild = new ReadModelRebuild(dsl, transactions, log::deliverTo);
        assertEquals(List.of("daily_summary", "payments_list"),
                models.stream().map(ReadModel::consumer).sorted().toList());
        for (ReadModel model : models) {
            String before = rows(model);
            assertTrue(before.contains(merchant.merchantId().value()), before);
            int handled = handled(model);

            assertEquals(handled, rebuild.rebuild(model));

            assertEquals(before, rows(model), model.consumer());
            assertEquals(handled, handled(model));
        }
    }

    @Test
    void wrongRowsAreCorrected() {
        for (ReadModel model : models) {
            String before = rows(model);
            dsl.execute("delete from " + table(model) + " where merchant_id = ?", merchant.merchantId().value());
            dsl.execute("update " + table(model) + " set currency = 'JPY' where currency = 'USD'");

            new ReadModelRebuild(dsl, transactions, log::deliverTo).rebuild(model);

            assertEquals(before, rows(model), model.consumer());
        }
    }

    @Test
    void aBrokerThatHasLostEventsLeavesTheRowsAlone() {
        String relayed = pay(1_000);
        models.forEach(log::deliverTo);
        dsl.insertInto(OUTBOX_BROKER_OFFSETS, OUTBOX_BROKER_OFFSETS.EVENT_ID, OUTBOX_BROKER_OFFSETS.TOPIC,
                        OUTBOX_BROKER_OFFSETS.PARTITION_NO, OUTBOX_BROKER_OFFSETS.RECORD_OFFSET,
                        OUTBOX_BROKER_OFFSETS.RELAYED_AT)
                .select(dsl.select(OUTBOX_EVENTS.ID, DSL.val("ledgerline.payments.v1"), DSL.val(99),
                                DSL.rowNumber().over().cast(Long.class), OUTBOX_EVENTS.OCCURRED_AT)
                        .from(OUTBOX_EVENTS).where(OUTBOX_EVENTS.AGGREGATE_ID.eq(relayed)))
                .onConflictDoNothing()
                .execute();
        for (ReadModel model : models) {
            String before = rows(model);
            int handled = handled(model);
            ReadModelRebuild onAnEmptyBroker = new ReadModelRebuild(dsl, transactions, handler -> {
            });

            assertThrows(IllegalStateException.class, () -> onAnEmptyBroker.rebuild(model));

            assertEquals(before, rows(model), model.consumer());
            assertEquals(handled, handled(model));
        }
    }

    @Test
    void theCommandRefusesANameItDoesNotKnow() {
        assertEquals(2, ReadModelRebuildMain.rebuild(context, List.of("payments_list", "payment_list")));
        assertFalse(rows(models.getFirst()).isEmpty());
    }

    private String pay(long amount) {
        String id = intents.create(merchant.merchantId(), amount, CurrencyCode.CAD, "rebuild", Map.of()).id();
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), id,
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, call));
        return id;
    }

    private int handled(ReadModel model) {
        return dsl.fetchCount(CONSUMER_DEDUPE, CONSUMER_DEDUPE.CONSUMER.eq(model.consumer()));
    }

    /** Every column of every row. */
    private String rows(ReadModel model) {
        return dsl.fetchSingle("select coalesce(string_agg(r::text, E'\\n' order by r::text), '') from "
                + table(model) + " r").get(0, String.class);
    }

    private static String table(ReadModel model) {
        return switch (model.consumer()) {
            case "payments_list" -> "rm_payments_list";
            case "daily_summary" -> "rm_merchant_daily_summary";
            default -> throw new IllegalArgumentException(model.consumer());
        };
    }
}
