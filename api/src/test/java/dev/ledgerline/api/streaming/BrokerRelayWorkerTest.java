package dev.ledgerline.api.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.ledgerline.api.outbox.OutboxMode;
import dev.ledgerline.api.outbox.OutboxProperties;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BrokerRelayWorkerTest {

    @ParameterizedTest
    @CsvSource({"WEBHOOKS, true, false", "BROKER, true, true", "BOTH, true, true", "BOTH, false, false"})
    void startsOnlyInAModeThatSendsToTheBroker(OutboxMode mode, boolean relayEnabled, boolean starts) {
        BrokerRelayWorker worker = new BrokerRelayWorker(List.of(mock(BatchRelay.class)),
                new OutboxProperties(mode, new OutboxProperties.Relay(relayEnabled, 10, 1)));

        assertEquals(starts, worker.isAutoStartup());
    }

    @Test
    void carriesOnAfterAFailureAndStops() throws Exception {
        BatchRelay relay = mock(BatchRelay.class);
        CountDownLatch polls = new CountDownLatch(3);
        when(relay.relayBatch()).thenAnswer(call -> {
            polls.countDown();
            throw new BrokerRelayException(1, null);
        });
        BrokerRelayWorker worker = new BrokerRelayWorker(List.of(relay),
                new OutboxProperties(OutboxMode.BOTH, new OutboxProperties.Relay(true, 10, 1)));

        worker.start();
        assertTrue(polls.await(10, TimeUnit.SECONDS), "a failed batch must not end the worker");
        assertTrue(worker.isRunning());

        worker.stop();
        assertFalse(worker.isRunning());
    }

    @Test
    void aRelayThatHangsDoesNotHoldUpTheOther() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        BatchRelay hanging = mock(BatchRelay.class);
        when(hanging.relayBatch()).thenAnswer(call -> {
            release.await();
            return 0;
        });
        BatchRelay other = mock(BatchRelay.class);
        CountDownLatch polls = new CountDownLatch(3);
        when(other.relayBatch()).thenAnswer(call -> {
            polls.countDown();
            return 0;
        });
        BrokerRelayWorker worker = new BrokerRelayWorker(List.of(hanging, other),
                new OutboxProperties(OutboxMode.BOTH, new OutboxProperties.Relay(true, 10, 1)));

        worker.start();
        try {
            assertTrue(polls.await(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            worker.stop();
        }
    }
}
