package dev.ledgerline.api.readmodels;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.payouts.PayoutTestClock;
import dev.ledgerline.api.streaming.OutboxLog;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.web.reports.ReadModelStatusController;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/** The delay rises while a consumer is paused and falls when it has caught up. */
@AutoConfigureMockMvc
class ReadModelStatusIT extends PostgresIT {

    private static final Duration SETTLE = Duration.ofMinutes(10);

    @TestConfiguration(proxyBeanMethods = false)
    static class Setup {

        @Bean
        @Primary
        PayoutTestClock testClock() {
            return new PayoutTestClock(Instant.parse("2026-10-17T12:00:00Z"));
        }

        /** As with the setting on, but the test plays the consumer. */
        @Bean
        @Primary
        ReadModelStatus enabledStatus(DailySummaryReadModel readModel, DSLContext dsl, PayoutTestClock clock) {
            return new ReadModelStatus(true, List.of(readModel), dsl, clock, SETTLE);
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private WebhookEnvelopeRenderer envelopes;
    @Autowired
    private EventPublisher publisher;
    @Autowired
    private MeterRegistry metrics;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private PayoutTestClock clock;
    @Autowired
    private DailySummaryReadModel readModel;
    @Autowired
    private ReadModelStatus status;

    private OutboxLog log;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void aConsumerThatHasCaughtUp() {
        OutboxLog.rewind(dsl, readModel.consumer());
        log = new OutboxLog(dsl, envelopes, transactions, clock);
        log.deliverTo(readModel);
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void theDelayRisesWhileTheConsumerIsPausedAndFallsAfterwards() throws Exception {
        assertDelay(0);

        publish("payment_intent");
        clock.advance(Duration.ofMillis(1_500));
        assertDelay(1_500);
        publish("payment_intent");
        clock.advance(Duration.ofSeconds(60));
        assertDelay(61_500);

        log.deliverTo(readModel);
        assertDelay(0);
        clock.advance(Duration.ofSeconds(60));
        assertDelay(0);
    }

    @Test
    void anEventOfAnotherTopicIsNoDelay() throws Exception {
        publish("payout");
        clock.advance(Duration.ofSeconds(5));

        assertDelay(0);
    }

    @Test
    void anEventThatCommitsLateIsStillSeen() throws Exception {
        CountDownLatch numbered = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            Future<?> slow = other.submit(() -> transactions.inTransaction(() -> {
                publishInTransaction("payment_intent");
                numbered.countDown();
                await(commit);
            }));
            try {
                await(numbered);
                publish("payment_intent");
                log.deliverTo(readModel);
                assertDelay(0);
                assertDelay(0);
            } finally {
                commit.countDown();
            }
            slow.get(10, TimeUnit.SECONDS);
        }
        clock.advance(Duration.ofSeconds(3));

        assertDelay(3_000);
    }

    @Test
    void aConsumerThatStartsAgainIsBehindAgain() {
        ReadModelStatus impatient = new ReadModelStatus(true, List.of(readModel), dsl, clock, Duration.ZERO);
        publish("payment_intent");
        clock.advance(Duration.ofSeconds(5));
        log.deliverTo(readModel);
        for (int look = 0; look < 3; look++) {
            assertEquals(Duration.ZERO, impatient.lag(readModel.consumer()));
        }

        OutboxLog.rewind(dsl, readModel.consumer());

        assertEquals(true, impatient.lag(readModel.consumer()).compareTo(Duration.ofSeconds(5)) >= 0);
    }

    @Test
    void nothingIsListedWhileReadModelsAreOff() {
        ReadModelStatus off = new ReadModelStatus(false, List.of(readModel), dsl, clock, SETTLE);

        assertEquals(new ReadModelStatusController.ReadModelStatusResponse(false, List.of()),
                new ReadModelStatusController(off).get());
    }

    private void assertDelay(long millis) throws Exception {
        mockMvc.perform(get("/v1/read_models/status").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.consumers.length()").value(1))
                .andExpect(jsonPath("$.consumers[0].consumer").value("daily_summary"))
                .andExpect(jsonPath("$.consumers[0].lag_ms").value(millis));
        assertEquals(millis / 1000.0, metrics.get("ledgerline.read.model.lag").tag("consumer", "daily_summary")
                .gauge().value());
    }

    private void publish(String aggregateType) {
        transactions.inTransaction(() -> publishInTransaction(aggregateType));
    }

    private void publishInTransaction(String aggregateType) {
        publisher.publish(new DomainEvent(aggregateType + ".canceled", aggregateType, ids.next("pi"),
                merchant.merchantId(), Map.of("state", "canceled"), clock.instant()));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("the other transaction did not get there");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
