package dev.ledgerline.load;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The counters a load simulation leaves for the summary writer, and the run's own status lines.
 *
 * <ul>
 *   <li>{@code build/reports/errors.json}: every non-201 response classified by HTTP status and
 *       problem {@code code} ({@link LoadErrors});
 *   <li>{@code build/reports/load-counters.json}: the observed responses, the client-visible
 *       conflicts, and the delta of the API's {@code ledgerline_concurrency_retries_total} counter
 *       between the samples taken at the start and the end of the measured window.
 * </ul>
 *
 * <p>The retry metric is the authoritative one (decision K48): the idempotency filter retries
 * conflicts server-side, so a count of 409/503 answers on the client measures exhausted retries,
 * not retries. {@link #startRun(String)} scrapes {@code /actuator/prometheus} before injection and
 * {@link #writeAndReport()} scrapes it again afterwards; the delta divided by the window is
 * {@code conflict_retries_per_sec}. A failed scrape is recorded as {@code -1} and printed as
 * unavailable rather than reported as zero.
 *
 * <p>{@link #writeAndReport()} runs from {@code after()}; the {@code LOAD RESULT}, {@code LOAD
 * ERRORS} and {@code LOAD RETRIES} lines are printed by the summary writer afterwards, so they
 * describe the same files the assertions and the archived report use.
 */
final class LoadCounters {

    static final Path ERRORS_FILE = Path.of("build", "reports", "errors.json");
    static final Path COUNTERS_FILE = Path.of("build", "reports", "load-counters.json");

    private static final AtomicLong RESPONSES = new AtomicLong();
    private static final AtomicLong CONFLICTS = new AtomicLong();

    private static LoadErrors errors = new LoadErrors();
    private static String prometheusUrl;
    private static LoadRetries.Sample before;
    private static long startedNanos;

    private LoadCounters() {
    }

    /** Clears the previous run's counters and reports; called by every simulation before it starts. */
    static void reset() {
        RESPONSES.set(0);
        CONFLICTS.set(0);
        errors = new LoadErrors();
        prometheusUrl = null;
        before = null;
        startedNanos = System.nanoTime();
        deleteQuietly(ERRORS_FILE);
        deleteQuietly(COUNTERS_FILE);
    }

    /** Resets the counters and takes the "before" sample of the API's retry metric. */
    static void startRun(String baseUrl) {
        reset();
        prometheusUrl = LoadRetries.prometheusUrl(baseUrl);
        before = LoadRetries.scrape(prometheusUrl).orElse(null);
        System.out.printf(Locale.ROOT, "LOAD RETRIES: %s %s%n", prometheusUrl,
                before == null ? "(unavailable)" : "= " + before.retries());
        LoadEnvironment.print("before");
    }

    /** Records one observed response with its body, so the error can be classified by problem code. */
    static void record(String status, String body) {
        RESPONSES.incrementAndGet();
        if ("409".equals(status) || "503".equals(status)) {
            CONFLICTS.incrementAndGet();
        }
        errors.record(status, body);
    }

    static void writeAndReport() {
        LoadRetries.Sample after = prometheusUrl == null ? null : LoadRetries.scrape(prometheusUrl).orElse(null);
        double windowSeconds = Math.max(0.0, (System.nanoTime() - startedNanos) / 1_000_000_000.0);
        long serverRetries = -1;
        if (before != null && after != null && after.retries() >= before.retries()) {
            serverRetries = after.retries() - before.retries();
        }
        long responses = RESPONSES.get();
        long conflicts = CONFLICTS.get();

        write(COUNTERS_FILE, countersJson(responses, conflicts, serverRetries, windowSeconds));
        errors.write(ERRORS_FILE);

        System.out.printf(Locale.ROOT, "RETRY RATE: conflicts=%d responses=%d retry_rate=%.2f%%%n",
                conflicts, responses, responses == 0 ? 0.0 : 100.0 * conflicts / responses);
        if (serverRetries < 0) {
            System.out.printf(Locale.ROOT, "LOAD RETRIES: unavailable (%s)%n",
                    prometheusUrl == null ? "no Prometheus endpoint for this simulation" : prometheusUrl);
        } else {
            System.out.printf(Locale.ROOT,
                    "LOAD RETRIES: %s +%d over %.3fs = %s/s (before=%d after=%d)%n",
                    LoadRetries.METRIC, serverRetries, windowSeconds,
                    LoadRetries.format(serverRetries / windowSeconds), before.retries(), after.retries());
        }
        LoadEnvironment.print("after");
    }

    private static String countersJson(long responses, long conflicts, long serverRetries, double windowSeconds) {
        return """
                {
                  "responses": %d,
                  "conflict_responses": %d,
                  "server_retries": %d,
                  "window_seconds": %.3f,
                  "retries_before": %d,
                  "retries_after": %d,
                  "prometheus_url": "%s"
                }
                """.formatted(responses, conflicts, serverRetries, windowSeconds,
                before == null ? -1 : before.retries(),
                before == null || serverRetries < 0 ? -1 : before.retries() + serverRetries,
                prometheusUrl == null ? "" : prometheusUrl);
    }

    private static void write(Path file, String content) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot write " + file, failure);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // a stale report is overwritten by writeAndReport; the run should not fail on this
        }
    }
}
