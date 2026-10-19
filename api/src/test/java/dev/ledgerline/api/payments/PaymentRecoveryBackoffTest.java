package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** FR-1.14's exact schedule: 1 s, 2 s, 4 s … capped at 60 s. */
class PaymentRecoveryBackoffTest {

    private static final PaymentsProperties.Recovery RECOVERY = PaymentsProperties.Recovery.defaults();

    @Test
    void doublesEachTimeAndStaysAtTheCap() {
        List<Duration> waits = java.util.stream.IntStream.rangeClosed(1, 9)
                .mapToObj(attempt -> PaymentRecovery.backoff(RECOVERY, attempt))
                .toList();
        assertEquals(List.of(
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                Duration.ofSeconds(4),
                Duration.ofSeconds(8),
                Duration.ofSeconds(16),
                Duration.ofSeconds(32),
                Duration.ofSeconds(60),
                Duration.ofSeconds(60),
                Duration.ofSeconds(60)), waits);
    }

    @Test
    void aCustomInitialAndCapAreHonoured() {
        PaymentsProperties.Recovery recovery = new PaymentsProperties.Recovery(true, 1000, 10, 500, 1500);
        assertEquals(Duration.ofMillis(500), PaymentRecovery.backoff(recovery, 1));
        assertEquals(Duration.ofMillis(1000), PaymentRecovery.backoff(recovery, 2));
        assertEquals(Duration.ofMillis(1500), PaymentRecovery.backoff(recovery, 3));
        assertEquals(Duration.ofMillis(1500), PaymentRecovery.backoff(recovery, 4));
    }
}
