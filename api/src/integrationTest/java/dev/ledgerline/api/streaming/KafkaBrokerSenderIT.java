package dev.ledgerline.api.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.streaming.BrokerSender.Message;
import dev.ledgerline.api.streaming.BrokerSender.Outcome;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Run it with {@code -Pledgerline.streaming=true}. */
@Tag("streaming")
class KafkaBrokerSenderIT {

    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(2);

    /**
     * Once the client has noticed that the broker is gone, handing over a message waits for the
     * whole timeout. Ten messages must not wait ten times.
     */
    @Test
    void aRoundToADeadBrokerFailsAfterOneTimeoutAndNotOnePerMessage() throws Exception {
        try (RedpandaBroker broker = new RedpandaBroker().start()) {
            KafkaBrokerSender sender = new KafkaBrokerSender(
                    new StreamingProperties(broker.bootstrapServers(), 3, DELIVERY_TIMEOUT, Duration.ofMinutes(10)));
            try {
                assertEquals(10, sender.send(messages()).confirmed().size());
                broker.kill();
                Thread.sleep(1_000);

                long start = System.nanoTime();
                Outcome outcome = sender.send(messages());
                Duration took = Duration.ofNanos(System.nanoTime() - start);

                assertEquals(List.of(), outcome.confirmed());
                assertTrue(outcome.failure().isPresent());
                assertTrue(took.compareTo(DELIVERY_TIMEOUT.multipliedBy(4)) < 0, "it took " + took);

                broker.restart();
                assertEquals(10, sender.send(messages()).confirmed().size(), "a new connection works again");
            } finally {
                sender.close();
            }
        }
    }

    private static List<Message> messages() {
        return IntStream.range(0, 10)
                .mapToObj(i -> new Message("id-" + i, Topics.LEDGER, "key-" + i, new byte[] {1}))
                .toList();
    }
}
