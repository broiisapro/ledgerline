package dev.ledgerline.sim.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.ProcessorEngine.Delivery;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.rail.RailEngine.CreateRequest;
import dev.ledgerline.sim.rail.RailEngine.MoneyRequest;
import dev.ledgerline.sim.rail.RailEngine.Result;
import dev.ledgerline.sim.rail.RailEngine.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The rail's rules: who can close a request, when it expires, and what the seed decides. */
class SimulatedRailEngineTest {

    private static final long SEED = 20261017L;
    private static final Instant T0 = Instant.parse("2026-10-17T12:00:00Z");
    private static final Instant EXPIRY = T0.plus(Duration.ofHours(1));

    private final SimClock clock = SimClock.at(T0);
    private final RailEngine rail = engine(FaultInjection.clean(SEED), clock);

    @Test
    void aNewRequestIsOpenAndFoundByReferenceAndKey() {
        Result created = rail.create(request("key-1"));

        MoneyRequest request = created.request();
        assertThat(created.delivery()).isEqualTo(Delivery.DELIVERED);
        assertThat(request.railRef()).startsWith("rail_");
        assertThat(request.status()).isEqualTo(Status.REQUESTED);
        assertThat(request.amountMinor()).isEqualTo(2_500);
        assertThat(request.payerHandle()).isEqualTo("payer@example.test");
        assertThat(request.createdAt()).isEqualTo(T0);
        assertThat(request.resolvedAt()).isNull();
        assertThat(rail.byRef(request.railRef())).contains(request);
        assertThat(rail.byIdempotencyKey("key-1")).contains(request);
    }

    @Test
    void aReplayReturnsTheRecordedRequestAndCreatesNoSecondOne() {
        MoneyRequest first = rail.create(request("key-1")).request();
        clock.advance(Duration.ofMinutes(5));
        rail.accept(first.railRef());

        MoneyRequest replay = rail.create(request("key-1")).request();

        assertThat(replay.railRef()).isEqualTo(first.railRef());
        assertThat(replay.createdAt()).isEqualTo(T0);
        assertThat(replay.status()).isEqualTo(Status.ACCEPTED);
        assertThat(settledRows(rail)).hasSize(1);
    }

    @Test
    void thePayerAcceptsOrDeclinesAndTheMerchantCancels() {
        String accepted = ref("accept");
        String declined = ref("decline");
        String cancelled = ref("cancel");
        clock.advance(Duration.ofMinutes(1));

        assertThat(rail.accept(accepted).orElseThrow().request()).satisfies(request -> {
            assertThat(request.status()).isEqualTo(Status.ACCEPTED);
            assertThat(request.declineCode()).isNull();
            assertThat(request.resolvedAt()).isEqualTo(T0.plusSeconds(60));
        });
        assertThat(rail.decline(declined).orElseThrow().request()).satisfies(request -> {
            assertThat(request.status()).isEqualTo(Status.DECLINED);
            assertThat(request.declineCode()).isEqualTo("payer_declined");
        });
        assertThat(rail.cancel(cancelled).orElseThrow().request().status()).isEqualTo(Status.CANCELLED);
    }

    @Test
    void repeatingTheClosingActionIsHarmlessAndAnyOtherActionIsRefused() {
        String ref = ref("closed");
        MoneyRequest accepted = rail.accept(ref).orElseThrow().request();
        clock.advance(Duration.ofMinutes(1));

        assertThat(rail.accept(ref)).contains(new Result(accepted, true, Delivery.DELIVERED));
        assertThat(rail.decline(ref)).contains(new Result(accepted, false, Delivery.DELIVERED));
        assertThat(rail.cancel(ref)).contains(new Result(accepted, false, Delivery.DELIVERED));
        clock.advance(Duration.ofDays(1));
        assertThat(rail.byRef(ref)).as("a closed request never expires").contains(accepted);
    }

    @Test
    void aRequestExpiresExactlyWhenTheClockReachesItsExpiry() {
        String ref = ref("expiry");
        clock.advance(Duration.ofHours(1).minusNanos(1));
        assertThat(rail.byRef(ref).orElseThrow().status()).isEqualTo(Status.REQUESTED);

        clock.advance(Duration.ofNanos(1));
        assertThat(rail.byRef(ref).orElseThrow().status()).isEqualTo(Status.EXPIRED);

        clock.advance(Duration.ofDays(3));
        assertThat(rail.byRef(ref).orElseThrow().resolvedAt())
                .as("expiry is dated when it happened, not when it was read").isEqualTo(EXPIRY);
        Result late = rail.accept(ref).orElseThrow();
        assertThat(late.applied()).isFalse();
        assertThat(late.request().status()).isEqualTo(Status.EXPIRED);
        assertThat(rail.settlementCsv(java.time.LocalDate.of(2026, 10, 20)).lines()).hasSize(1);
    }

    @Test
    void aRequestThatArrivesAfterItsExpiryIsExpiredFromTheStart() {
        clock.advance(Duration.ofHours(2));

        assertThat(rail.create(request("late")).request().status()).isEqualTo(Status.EXPIRED);
    }

    @Test
    void callerErrorsThrowAndUnknownReferencesAreEmpty() {
        assertThatThrownBy(() -> rail.create(new CreateRequest("k", "p", 0, CurrencyCode.CAD, null, EXPIRY,
                null, null))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rail.create(new CreateRequest("k", "p", 100, CurrencyCode.USD, null, EXPIRY,
                null, null))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("CAD");
        assertThatThrownBy(() -> new CreateRequest("k", " ", 100, CurrencyCode.CAD, null, EXPIRY, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(rail.accept("rail_missing")).isEmpty();
        assertThat(rail.decline(null)).isEmpty();
        assertThat(rail.cancel("rail_missing")).isEmpty();
        assertThat(rail.byRef("rail_missing")).isEmpty();
        assertThat(rail.byIdempotencyKey(null)).isEmpty();
    }

    @Test
    void theSameSeedGivesTheSameOutcomesInAnyOrder() {
        FaultInjection faults = new FaultInjection(0.5, 0.2, 0.2, 0, 0, 0, 0, 0, 0, SEED);
        List<String> keys = IntStream.range(0, 200).mapToObj(index -> "key-" + index).toList();

        List<String> forward = outcomes(engine(faults, SimClock.at(T0)), keys);
        List<String> backward = outcomes(engine(faults, SimClock.at(T0)), keys.reversed()).reversed();
        List<String> otherSeed = outcomes(engine(faults.withSeed(1), SimClock.at(T0)), keys);

        assertThat(backward).isEqualTo(forward);
        assertThat(otherSeed).isNotEqualTo(forward);
        assertThat(forward).anyMatch(outcome -> outcome.contains("ACCEPTED"))
                .anyMatch(outcome -> outcome.contains("insufficient_funds"))
                .anyMatch(outcome -> outcome.contains("payer_bank_rejected"))
                .anyMatch(outcome -> outcome.contains("TIMED_OUT"))
                .anyMatch(outcome -> outcome.contains("SERVER_ERROR"));
    }

    @Test
    void aFaultyFirstAnswerStillRecordsTheRequest() {
        for (FaultInjection faults : List.of(
                new FaultInjection(0, 1, 0, 0, 0, 0, 0, 0, 0, SEED),
                new FaultInjection(0, 0, 1, 0, 0, 0, 0, 0, 0, SEED))) {
            Delivery expected = faults.timeoutProbability() == 1 ? Delivery.TIMED_OUT : Delivery.SERVER_ERROR;
            RailEngine faulty = engine(faults, SimClock.at(T0));

            Result first = faulty.create(request("key-1"));
            assertThat(first.delivery()).isEqualTo(expected);
            assertThat(faulty.byIdempotencyKey("key-1")).contains(first.request());
            assertThat(faulty.create(request("key-1")).delivery()).isEqualTo(Delivery.DELIVERED);

            Result cancelled = faulty.cancel(first.request().railRef()).orElseThrow();
            assertThat(cancelled.delivery()).isEqualTo(expected);
            assertThat(faulty.byIdempotencyKey("key-1").orElseThrow().status()).isEqualTo(Status.CANCELLED);
            assertThat(faulty.cancel(first.request().railRef()).orElseThrow())
                    .isEqualTo(new Result(cancelled.request(), true, Delivery.DELIVERED));
        }
    }

    @Test
    void whenThePayerAndTheMerchantActTogetherExactlyOneWins() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 200; round++) {
                String ref = ref("race-" + round);
                CountDownLatch start = new CountDownLatch(1);
                List<Callable<Result>> actions = List.of(() -> rail.accept(ref).orElseThrow(),
                        () -> rail.cancel(ref).orElseThrow(), () -> rail.decline(ref).orElseThrow());
                List<Future<Result>> running = new ArrayList<>();
                for (Callable<Result> action : actions) {
                    running.add(pool.submit(() -> {
                        start.await();
                        return action.call();
                    }));
                }
                start.countDown();
                int applied = 0;
                for (Future<Result> result : running) {
                    applied += result.get().applied() ? 1 : 0;
                }
                assertThat(applied).isEqualTo(1);
            }
        }
    }

    static RailEngine engine(FaultInjection faults, SimClock clock) {
        return new SimulatedRailEngine(clock, () -> faults);
    }

    private static List<String> outcomes(RailEngine engine, List<String> keys) {
        return keys.stream().map(key -> {
            Result created = engine.create(request(key));
            MoneyRequest accepted = engine.accept(created.request().railRef()).orElseThrow().request();
            return created.delivery() + " " + accepted.railRef() + " " + accepted.status() + " "
                    + accepted.declineCode();
        }).toList();
    }

    private static List<String> settledRows(RailEngine engine) {
        return engine.settlementCsv(java.time.LocalDate.of(2026, 10, 17)).lines().skip(1).toList();
    }

    private String ref(String key) {
        return rail.create(request(key)).request().railRef();
    }

    private static CreateRequest request(String key) {
        return new CreateRequest(key, "payer@example.test", 2_500, CurrencyCode.CAD, "Invoice 7", EXPIRY,
                "mr_" + key, "mch_1");
    }
}
