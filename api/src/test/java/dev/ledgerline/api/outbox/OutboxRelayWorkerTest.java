package dev.ledgerline.api.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OutboxRelayWorkerTest {

    @ParameterizedTest
    @CsvSource({"WEBHOOKS, 1", "BOTH, 1", "BROKER, 0"})
    void webhooksAreFannedOutOnlyInAModeThatSendsThem(OutboxMode mode, int batches) {
        OutboxRelay relay = mock(OutboxRelay.class);

        new OutboxRelayWorker(relay, new OutboxProperties(mode, null)).poll();

        verify(relay, times(batches)).relayBatch();
    }

    @Test
    void withoutASettingOnlyWebhooksAreSent() {
        assertEquals(OutboxMode.WEBHOOKS, new OutboxProperties(null, null).mode());
    }
}
