package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static dev.ledgerline.sim.EngineFixtures.T0;
import static dev.ledgerline.sim.ProcessorEngine.EventTypes.DISPUTE_LOST;
import static dev.ledgerline.sim.ProcessorEngine.EventTypes.DISPUTE_OPENED;
import static dev.ledgerline.sim.ProcessorEngine.EventTypes.DISPUTE_WON;
import static dev.ledgerline.sim.ProcessorEngine.EventTypes.PAYOUT_FAILED;
import static dev.ledgerline.sim.ProcessorEngine.EventTypes.PAYOUT_PAID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import dev.ledgerline.sim.ProcessorEngine.Event;
import dev.ledgerline.sim.ProcessorEngine.PayoutRequest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * FR-1.16: the event feed announces disputes and payout resolutions after their configured delays,
 * ordered and stable for a given seed, paged by an opaque cursor.
 */
class EventsFeedTest {

    @Test
    void aDisputeChargeAnnouncesOpenedThenResolved() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);
        ProcessorEngine.Result charge = engine.charge(new ChargeRequest(
                "d1", 7_500, CAD, "pm_test_dispute", "pi_1", "mch_1", null));

        assertThat(engine.events(null, 10)).isEmpty();

        clock.advance(Duration.ofSeconds(2));
        List<Event> opened = engine.events(null, 10);
        assertThat(opened).hasSize(1);
        Event disputeOpened = opened.getFirst();
        String disputeRef = engine.chargeByRef(charge.processorRef()).orElseThrow().dispute().processorRef();
        assertThat(disputeOpened.type()).isEqualTo(DISPUTE_OPENED);
        assertThat(disputeOpened.occurredAt()).isEqualTo(T0.plusSeconds(2));
        assertThat(disputeOpened.id()).startsWith("evt_");
        assertThat(disputeOpened.data())
                .containsEntry("charge_ref", charge.processorRef())
                .containsEntry("processor_ref", disputeRef)
                .containsEntry("amount_minor", 7_500L)
                .containsEntry("currency", "CAD")
                .containsEntry("merchant_ref", "mch_1")
                .containsEntry("object_id", "pi_1");

        clock.advance(Duration.ofSeconds(10));
        List<Event> resolved = engine.events(null, 10);
        assertThat(resolved).hasSize(2);
        boolean won = engine.chargeByRef(charge.processorRef()).orElseThrow().dispute().won();
        assertThat(resolved.get(1).type()).isEqualTo(won ? DISPUTE_WON : DISPUTE_LOST);
        assertThat(resolved.get(1).occurredAt()).isEqualTo(T0.plusSeconds(12));
        assertThat(resolved.get(1).data()).containsEntry("charge_ref", charge.processorRef());
    }

    @Test
    void disputeEventsAreIdenticalAcrossEngineInstancesWithTheSameSeed() {
        SimClock first = SimClock.at(T0);
        SimClock second = SimClock.at(T0);
        SimulatedProcessorEngine one = EngineFixtures.engine(FaultInjection.clean(SEED), first);
        SimulatedProcessorEngine two = EngineFixtures.engine(FaultInjection.clean(SEED), second);
        one.charge(ChargeRequest.of("d1", 7_500, CAD, "pm_test_dispute"));
        two.charge(ChargeRequest.of("d1", 7_500, CAD, "pm_test_dispute"));

        first.advance(Duration.ofSeconds(12));
        second.advance(Duration.ofSeconds(12));

        assertThat(two.events(null, 10)).isEqualTo(one.events(null, 10));
    }

    @Test
    void aPaidPayoutAnnouncesPaid() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);
        ProcessorEngine.Result payout = engine.payout(new PayoutRequest(
                "p1", 5_000, CAD, "bank_acct_1", "po_1", "mch_1"));

        assertThat(engine.events(null, 10)).isEmpty();
        clock.advance(Duration.ofSeconds(2));

        List<Event> events = engine.events(null, 10);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().type()).isEqualTo(PAYOUT_PAID);
        assertThat(events.getFirst().occurredAt()).isEqualTo(T0.plusSeconds(2));
        assertThat(events.getFirst().data())
                .containsEntry("processor_ref", payout.processorRef())
                .containsEntry("amount_minor", 5_000L)
                .containsEntry("currency", "CAD")
                .containsEntry("destination_ref", "bank_acct_1")
                .containsEntry("merchant_ref", "mch_1")
                .containsEntry("object_id", "po_1");
    }

    @Test
    void aFailedPayoutAnnouncesFailedWithItsCode() {
        FaultInjection alwaysFails = new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 1.0, SEED);
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(alwaysFails, clock);
        engine.payout(PayoutRequest.of("p1", 5_000, CAD, "bank_acct_1"));

        clock.advance(Duration.ofSeconds(2));

        Event event = engine.events(null, 10).getFirst();
        assertThat(event.type()).isEqualTo(PAYOUT_FAILED);
        assertThat(event.data()).containsKey("failure_code");
    }

    @Test
    void approvedChargesRefundsAndPayoutSubmissionsDoNotProduceEvents() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED));
        ProcessorEngine.Result charge = engine.charge(ChargeRequest.of("c1", 1_000, CAD, "pm_test_visa"));
        engine.refund(ProcessorEngine.RefundRequest.of("r1", charge.processorRef(), 100, CAD));
        engine.payout(PayoutRequest.of("p1", 1_000, CAD, "bank_acct_1"));

        assertThat(engine.events(null, 10)).isEmpty();
    }

    @Test
    void theFeedIsOrderedByOccurrenceAndPaginatesByCursor() {
        SimClock clock = SimClock.at(T0);
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED), clock);
        engine.charge(ChargeRequest.of("d1", 1_000, CAD, "pm_test_dispute"));
        clock.advance(Duration.ofSeconds(2));
        engine.charge(ChargeRequest.of("d2", 2_000, CAD, "pm_test_dispute"));
        clock.advance(Duration.ofSeconds(2));

        List<Event> all = engine.events(null, 10);
        assertThat(all).hasSize(2);
        assertThat(all.get(0).occurredAt()).isEqualTo(T0.plusSeconds(2));
        assertThat(all.get(1).occurredAt()).isEqualTo(T0.plusSeconds(4));
        assertThat(all.get(0).data()).containsEntry("amount_minor", 1_000L);
        assertThat(all.get(1).data()).containsEntry("amount_minor", 2_000L);

        List<Event> firstPage = engine.events(null, 1);
        assertThat(firstPage).containsExactly(all.get(0));
        List<Event> secondPage = engine.events(firstPage.getFirst().id(), 1);
        assertThat(secondPage).containsExactly(all.get(1));
        assertThat(engine.events(secondPage.getFirst().id(), 1)).isEmpty();
    }

    @Test
    void anUnknownCursorIsRejectedAndTheLimitMustBePositive() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED));

        assertThatThrownBy(() -> engine.events("evt_does_not_exist", 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.events(null, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
