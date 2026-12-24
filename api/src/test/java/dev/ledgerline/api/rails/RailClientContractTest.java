package dev.ledgerline.api.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.api.processor.ProcessorClient.SettlementFile;
import dev.ledgerline.api.rails.RailClient.CancelOutcome;
import dev.ledgerline.api.rails.RailClient.CreateOutcome;
import dev.ledgerline.api.rails.RailClient.RailRequest;
import dev.ledgerline.api.rails.RailClient.RailStatus;
import dev.ledgerline.api.rails.RailClient.State;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.rail.RailEngine;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * What every {@link RailClient} adapter must do, run against the embedded and the HTTP one. The payer
 * acts directly on the engine behind the adapter, because the port has no payer side; the demo's
 * {@link SimulatedPayer} has a test of its own.
 */
abstract class RailClientContractTest {

    static final long SEED = 20261017L;

    private static final AtomicInteger KEYS = new AtomicInteger();

    protected abstract RailClient client();

    protected abstract SimulatedPayer payer();

    /** The engine behind the adapter. */
    protected abstract RailEngine rail();

    protected abstract void faults(FaultInjection faults);

    protected abstract Instant now();

    protected abstract void advanceClock(Duration amount);

    @AfterEach
    void clearFaults() {
        faults(FaultInjection.clean(SEED));
    }

    @Test
    void aCreatedRequestReachesTheRailWithEveryField() {
        String key = key();
        RailRequest request = new RailRequest("mr_1", "mch_1", "payer+é@example.test", 2_500, CurrencyCode.CAD,
                "Invoice \"7\", päid", now().plusSeconds(3_600));

        RailStatus status = recorded(client().create(request, key));

        assertThat(status.state()).isEqualTo(State.REQUESTED);
        assertThat(status.declineCode()).isNull();
        assertThat(status.resolvedAt()).isNull();
        RailEngine.MoneyRequest stored = rail().byRef(status.railRef()).orElseThrow();
        assertThat(stored.idempotencyKey()).isEqualTo(key);
        assertThat(stored.objectId()).isEqualTo("mr_1");
        assertThat(stored.merchantRef()).isEqualTo("mch_1");
        assertThat(stored.payerHandle()).isEqualTo("payer+é@example.test");
        assertThat(stored.amountMinor()).isEqualTo(2_500);
        assertThat(stored.currency()).isEqualTo(CurrencyCode.CAD);
        assertThat(stored.memo()).isEqualTo("Invoice \"7\", päid");
        assertThat(stored.expiresAt()).isEqualTo(request.expiresAt());
    }

    @Test
    void repeatingACreateReturnsTheSameRequest() {
        String key = key();
        RailStatus first = recorded(client().create(request(), key));
        rail().accept(first.railRef());

        RailStatus replay = recorded(client().create(request(), key));

        assertThat(replay.railRef()).isEqualTo(first.railRef());
        assertThat(replay.state()).isEqualTo(State.ACCEPTED);
    }

    @Test
    void lookupReportsEveryFinalState() {
        String accepted = key();
        String declined = key();
        String expired = key();
        rail().accept(create(accepted));
        rail().decline(create(declined));
        create(expired);
        Instant actedAt = now();

        assertThat(client().lookup(accepted).orElseThrow()).satisfies(status -> {
            assertThat(status.state()).isEqualTo(State.ACCEPTED);
            assertThat(status.resolvedAt()).isEqualTo(actedAt);
        });
        assertThat(client().lookup(declined).orElseThrow()).satisfies(status -> {
            assertThat(status.state()).isEqualTo(State.DECLINED);
            assertThat(status.declineCode()).isEqualTo("payer_declined");
        });

        advanceClock(Duration.ofHours(1));
        assertThat(client().lookup(expired).orElseThrow()).satisfies(status -> {
            assertThat(status.state()).isEqualTo(State.EXPIRED);
            assertThat(status.resolvedAt()).isEqualTo(actedAt.plusSeconds(3_600));
        });
        assertThat(client().lookup("never seen & unknown")).isEmpty();
    }

    @Test
    void cancellingIsRepeatableAndReportsWhenThePayerWasFirst() {
        String open = create(key());
        String acceptedKey = key();
        String accepted = create(acceptedKey);
        rail().accept(accepted);

        assertThat(client().cancel(open)).isInstanceOfSatisfying(CancelOutcome.Cancelled.class, outcome ->
                assertThat(outcome.status().state()).isEqualTo(State.CANCELLED));
        assertThat(client().cancel(open)).isInstanceOf(CancelOutcome.Cancelled.class);
        assertThat(client().cancel(accepted))
                .isEqualTo(new CancelOutcome.Closed(client().lookup(acceptedKey).orElseThrow()));
        assertThat(client().cancel("rail_missing")).isEqualTo(new CancelOutcome.NotFound());
    }

    @Test
    void theDemosPayerAnswersARequestOnceAndHearsWhenItHasEnded() {
        SimulatedPayer payer = payer();
        String accepted = create(key());
        String declined = create(key());

        assertThat(payer.accept(accepted).orElseThrow()).satisfies(answer -> {
            assertThat(answer.applied()).isTrue();
            assertThat(answer.status().railRef()).isEqualTo(accepted);
            assertThat(answer.status().state()).isEqualTo(State.ACCEPTED);
        });
        assertThat(payer.decline(declined).orElseThrow()).satisfies(answer -> {
            assertThat(answer.applied()).isTrue();
            assertThat(answer.status().state()).isEqualTo(State.DECLINED);
            assertThat(answer.status().declineCode()).isEqualTo("payer_declined");
        });
        assertThat(payer.decline(accepted).orElseThrow()).satisfies(answer -> {
            assertThat(answer.applied()).isFalse();
            assertThat(answer.status().state()).isEqualTo(State.ACCEPTED);
        });
        assertThat(payer.accept("rail_missing")).isEmpty();
        assertThat(payer.decline("rail_missing")).isEmpty();
    }

    @Test
    void aLostAnswerIsUnknownAndLookupSettlesIt() {
        for (FaultInjection lost : List.of(
                new FaultInjection(0, 1, 0, 0, 0, 0, 0, 0, 0, SEED),
                new FaultInjection(0, 0, 1, 0, 0, 0, 0, 0, 0, SEED))) {
            faults(lost);
            String key = key();

            assertThat(client().create(request(), key)).isInstanceOf(CreateOutcome.Unknown.class);
            RailStatus status = client().lookup(key).orElseThrow();
            assertThat(status.state()).isEqualTo(State.REQUESTED);
            assertThat(recorded(client().create(request(), key))).isEqualTo(status);

            assertThat(client().cancel(status.railRef())).isInstanceOf(CancelOutcome.Unknown.class);
            assertThat(client().lookup(key).orElseThrow().state()).isEqualTo(State.CANCELLED);
        }
    }

    @Test
    void aRequestTheRailCannotCarryIsRejectedAndNotRecorded() {
        String key = key();
        RailRequest dollars = new RailRequest("mr_1", "mch_1", "payer@example.test", 100, CurrencyCode.USD, null,
                now().plusSeconds(60));

        assertThat(client().create(dollars, key)).isEqualTo(new CreateOutcome.Rejected("invalid_request"));
        assertThat(client().lookup(key)).isEmpty();
    }

    @Test
    void theSettlementFileHoldsAcceptedRequestsAndItsHash() {
        String key = key();
        String ref = create(key);
        rail().accept(ref);
        LocalDate today = now().atZone(ZoneOffset.UTC).toLocalDate();

        SettlementFile file = client().settlement(today);

        assertThat(file.businessDateUtc()).isEqualTo(today);
        assertThat(file.sha256()).matches("[0-9a-f]{64}").isEqualTo(client().settlement(today).sha256());
        assertThat(file.records()).filteredOn(record -> record.processorRef().equals(ref)).singleElement()
                .satisfies(record -> {
                    assertThat(record.recordType()).isEqualTo("MONEY_REQUEST");
                    assertThat(record.idempotencyKey()).isEqualTo(key);
                    assertThat(record.ledgerlineObjectId()).isEqualTo("mr_1");
                    assertThat(record.merchantRef()).isEqualTo("mch_1");
                    assertThat(record.grossMinor()).isEqualTo(2_500);
                    assertThat(record.processorFeeMinor()).isZero();
                    assertThat(record.netMinor()).isEqualTo(2_500);
                    assertThat(record.occurredAt()).isEqualTo(now());
                });
    }

    @Test
    void everyCallRefusesToRunInsideADatabaseTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> client().create(request(), key())).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().lookup("key")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().cancel("ref")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().settlement(LocalDate.of(2026, 10, 17)))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    private String create(String key) {
        return recorded(client().create(request(), key)).railRef();
    }

    private RailRequest request() {
        return new RailRequest("mr_1", "mch_1", "payer@example.test", 2_500, CurrencyCode.CAD, null,
                now().plusSeconds(3_600));
    }

    private static RailStatus recorded(CreateOutcome outcome) {
        assertThat(outcome).isInstanceOf(CreateOutcome.Recorded.class);
        return ((CreateOutcome.Recorded) outcome).status();
    }

    private static String key() {
        return "rail-" + KEYS.incrementAndGet();
    }
}
