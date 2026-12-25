package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.payments.es.PaymentIntentEvent;
import dev.ledgerline.api.recon.ReconTestClock;
import dev.ledgerline.api.recon.ReconTestConfiguration;
import dev.ledgerline.api.recon.ReconciliationFixtures;
import dev.ledgerline.api.recon.ReconciliationService;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/** A reconciliation run settles payments, and their events must say so too. */
@Import(ReconTestConfiguration.class)
class SettledPaymentsRebuildIT extends PostgresIT {

    // the test classes share a database and a date has one card run, so no other class may use it
    private static final LocalDate DATE = LocalDate.of(2026, 9, 27);

    @Autowired
    private ReconciliationService reconciliation;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private PaymentEvents events;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private ApplicationContext context;

    @Test
    void rebuildingKeepsTheSettlementOfAPayment() {
        Instant paidAt = Instant.parse("2026-09-27T12:00:00Z");
        clock.set(paidAt);
        ReconciliationFixtures fixtures = ReconciliationFixtures.from(context);
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        String id = fixtures.charge(merchant, 10_000, CurrencyCode.CAD, 320, paidAt).paymentIntentId();
        // the fixture writes only the row; loading it records the events up to here
        transactions.inTransaction(() -> events.load(id));
        assertEquals(0, rebuild(merchant), "before the run");

        reconciliation.run(DATE);

        String settlement = settlementOf(id);
        assertNotNull(settlement, "the run settled the payment");
        assertEquals(settlement, assertInstanceOf(PaymentIntentEvent.Settled.class,
                events.history(id).getLast().event()).settlementEntryId());
        assertEquals(0, rebuild(merchant), "the events know about the settlement");
        assertEquals(0, rebuild(merchant, "--write"));
        assertEquals(settlement, settlementOf(id));
    }

    private String settlementOf(String id) {
        return dsl.select(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID)
                .from(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.ID.eq(id))
                .fetchSingle(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID);
    }

    private int rebuild(AuthTestSupport.NewMerchant merchant, String... more) {
        List<String> arguments = new ArrayList<>(List.of(more));
        arguments.add("--merchant=" + merchant.merchantId().value());
        return EventSourcedRebuild.run(context, arguments);
    }
}
