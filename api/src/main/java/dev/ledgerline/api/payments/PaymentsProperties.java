package dev.ledgerline.api.payments;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Payments configuration ({@code ledgerline.payments.*}). The recovery worker's backoff is the
 * FR-1.14 schedule: 1 s, 2 s, 4 s … capped at 60 s on the injected clock.
 */
@ConfigurationProperties("ledgerline.payments")
public record PaymentsProperties(Recovery recovery) {

    public PaymentsProperties {
        recovery = recovery == null ? Recovery.defaults() : recovery;
    }

    /** The unknown-outcome recovery worker (FR-1.14). */
    public record Recovery(boolean enabled, long pollIntervalMs, int batchSize, long initialBackoffMs,
                           long maxBackoffMs) {

        public Recovery {
            pollIntervalMs = pollIntervalMs <= 0 ? 1000 : pollIntervalMs;
            batchSize = batchSize <= 0 ? 50 : batchSize;
            initialBackoffMs = initialBackoffMs <= 0 ? 1000 : initialBackoffMs;
            maxBackoffMs = maxBackoffMs <= 0 ? 60_000 : maxBackoffMs;
        }

        public static Recovery defaults() {
            return new Recovery(true, 1000, 50, 1000, 60_000);
        }

        public Duration initialBackoff() {
            return Duration.ofMillis(initialBackoffMs);
        }

        public Duration maxBackoff() {
            return Duration.ofMillis(maxBackoffMs);
        }
    }
}
