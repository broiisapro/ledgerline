package dev.ledgerline.api.webhooks;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.random.RandomGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The FR-1.20 retry schedule: immediately, 5 s, 5 min, 30 min, 2 h, 5 h, 10 h, 14 h, 20 h, 24 h —
 * ten attempts in total. Each delay is jittered by ±20 % <em>from its own base value</em>, never
 * compounding across retries, and the whole schedule can be compressed by
 * {@code ledgerline.webhooks.schedule-compression-factor} for demo and test runs.
 */
@Component
public class WebhookSchedule {

    static final List<Duration> DELAYS = List.of(
            Duration.ZERO,
            Duration.ofSeconds(5),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(5),
            Duration.ofHours(10),
            Duration.ofHours(14),
            Duration.ofHours(20),
            Duration.ofHours(24));

    private static final double JITTER = 0.2;

    private final double compressionFactor;
    private final RandomGenerator random;

    @Autowired
    public WebhookSchedule(WebhookProperties properties) {
        this(properties.scheduleCompressionFactor(), RandomGenerator.getDefault());
    }

    WebhookSchedule(double compressionFactor, RandomGenerator random) {
        this.compressionFactor = compressionFactor;
        this.random = random;
    }

    /** The total number of attempts in the schedule, including the immediate first one. */
    public int maxAttempts() {
        return DELAYS.size();
    }

    /**
     * The delay before the attempt that follows a failed attempt number, or empty when the failed
     * attempt was the last one in the schedule.
     */
    public Optional<Duration> delayAfter(int attemptNumber) {
        if (attemptNumber < 0 || attemptNumber >= DELAYS.size()) {
            return Optional.empty();
        }
        Duration base = DELAYS.get(attemptNumber);
        long compressedNanos = (long) (base.toNanos() / compressionFactor);
        Duration compressed = Duration.ofNanos(compressedNanos);
        long jittered = (long) (compressed.toNanos() * (1 - JITTER + random.nextDouble() * 2 * JITTER));
        return Optional.of(Duration.ofNanos(Math.max(0, jittered)));
    }
}
