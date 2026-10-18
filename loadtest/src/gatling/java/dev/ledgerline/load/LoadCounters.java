package dev.ledgerline.load;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The load simulations' own counters: how many responses were observed and how many of them were
 * client-visible conflicts ({@code 409}, {@code 503}). The idempotency filter retries conflicts
 * server-side, so its internal retries are invisible to a client; these counters are the honest
 * lower bound and what {@code conflict_retries_per_sec} and the hot-account retry rate report.
 *
 * <p>{@link #writeAndReport()} runs from {@code after()}: it prints the {@code RETRY RATE} line and
 * leaves {@code build/reports/load-counters.json} for the summary writer.
 */
final class LoadCounters {

    private static final AtomicLong RESPONSES = new AtomicLong();
    private static final AtomicLong CONFLICTS = new AtomicLong();

    private LoadCounters() {
    }

    /** Records one observed response status. */
    static void record(String status) {
        RESPONSES.incrementAndGet();
        if ("409".equals(status) || "503".equals(status)) {
            CONFLICTS.incrementAndGet();
        }
    }

    static void writeAndReport() {
        long responses = RESPONSES.get();
        long conflicts = CONFLICTS.get();
        Path file = Path.of("build", "reports", "load-counters.json");
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, "{\"responses\": " + responses + ", \"conflict_responses\": " + conflicts + "}\n",
                    StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot write " + file, failure);
        }
        System.out.printf(Locale.ROOT, "RETRY RATE: conflicts=%d responses=%d retry_rate=%.2f%%%n",
                conflicts, responses, responses == 0 ? 0.0 : 100.0 * conflicts / responses);
    }
}
