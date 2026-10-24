package dev.ledgerline.load;

import io.gatling.charts.stats.GeneralStats;
import io.gatling.charts.stats.LogFileData;
import io.gatling.charts.stats.LogFileReader;
import io.gatling.commons.stats.KO$;
import io.gatling.commons.stats.OK$;
import io.gatling.commons.stats.Status;
import io.gatling.core.config.GatlingConfiguration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import scala.Option;

/**
 * Writes {@code build/reports/summary.json} and prints the {@code LOAD RESULT}, {@code LOAD
 * ERRORS} and {@code LOAD RETRIES} lines from the newest Gatling run (FR-1.28), and is the
 * {@code writeLoadSummary} task's main class. The numbers come from Gatling's own run log through
 * {@code LogFileReader}, so the summary always agrees with the HTML report and the assertions that
 * decided the build:
 *
 * <ul>
 *   <li>{@code transfers_per_sec}: successful responses divided by the injection window;
 *   <li>{@code p50_ms}/{@code p95_ms}/{@code p99_ms}: response-time percentiles over successful
 *       responses (Gatling's percentiles);
 *   <li>{@code error_rate}: failed responses over all responses, in percent;
 *   <li>{@code conflict_retries_per_sec}: the delta of the API's own
 *       {@code ledgerline_concurrency_retries_total} counter (scraped from
 *       {@code /actuator/prometheus} by the simulation before and after the measured window) divided
 *       by the window length. Decision K48: the idempotency filter retries server-side, so a count
 *       of client-visible 409/503 answers is not a retry count. {@code -1} means the scrape was
 *       unavailable, never an invented zero;
 *   <li>{@code jvm}, {@code cpu}, {@code git_sha}: the environment the numbers were measured in, so
 *       the README can say where they were taken.
 * </ul>
 *
 * <p>{@code LOAD ERRORS} is the one line from {@code build/reports/errors.json}, which classifies
 * every non-201 response by HTTP status and RFC 9457 problem {@code code}; {@code LOAD RETRIES}
 * shows the raw counter, the window and the rate; {@code LOAD AVERAGE} records the machine's load
 * so a run taken beside other agents is recognisable as a pipeline check rather than a measurement.
 *
 * <p>Run with {@code ./gradlew :loadtest:gatlingRun --simulation=…}: the task is wired as a
 * finalizer, so it also writes the summary when Gatling fails an assertion.
 */
public final class LoadSummary {

    private static final Pattern SERVER_RETRIES = Pattern.compile("\"server_retries\"\\s*:\\s*(-?\\d+)");
    private static final Pattern WINDOW_SECONDS = Pattern.compile("\"window_seconds\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern ERROR_ENTRY = Pattern.compile(
            "\"status\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"code\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"count\"\\s*:\\s*(\\d+)");

    private LoadSummary() {
    }

    public static void main(String[] args) throws IOException {
        Path reportRoot = Path.of(args.length == 0 ? "build/reports/gatling" : args[0]).toAbsolutePath();
        Path runDir = newestRun(reportRoot);
        LogFileData data = read(runDir.resolve("simulation.log"));

        long injectStart = data.runInfo().injectStart();
        long injectEnd = data.runInfo().injectEnd();
        double durationSeconds = Math.max(1.0, (injectEnd - injectStart) / 1000.0);

        GeneralStats ok = generalStats(data, OK$.MODULE$);
        GeneralStats ko = generalStats(data, KO$.MODULE$);
        long successes = ok == null ? 0 : ok.count();
        long failures = ko == null ? 0 : ko.count();
        long total = successes + failures;
        double retryRate = retryRate();

        Summary summary = new Summary(
                successes / durationSeconds,
                ok == null ? 0 : percentile(ok, 50.0),
                ok == null ? 0 : percentile(ok, 95.0),
                ok == null ? 0 : percentile(ok, 99.0),
                total == 0 ? 0.0 : 100.0 * failures / total,
                retryRate,
                System.getProperty("java.vm.name") + " " + System.getProperty("java.version"),
                System.getProperty("os.name") + " " + System.getProperty("os.arch") + " ("
                        + Runtime.getRuntime().availableProcessors() + " cores)",
                gitSha());

        Path summaryFile = Path.of("build", "reports", summaryFileName(runDir));
        Files.createDirectories(summaryFile.toAbsolutePath().getParent());
        Files.writeString(summaryFile, summary.toJson(), StandardCharsets.UTF_8);

        System.out.printf(Locale.ROOT, "LOAD RESULT: transfers/s=%.1f p99_ms=%d errors=%.2f%%%n",
                summary.transfersPerSec(), summary.p99Ms(), summary.errorRate());
        System.out.println(errorsLine());
        System.out.println(retriesLine());
        LoadEnvironment.print("post-run");
        System.out.println("Load summary written to " + summaryFile.toAbsolutePath());
    }

    /**
     * The {@code LOAD ERRORS} line from the simulation's classification, or {@code none} when every
     * response was a 201. A missing file means the simulation's {@code after()} hook did not run,
     * so the line says so instead of claiming there were no errors.
     */
    private static String errorsLine() throws IOException {
        Path errors = Path.of("build", "reports", "errors.json");
        if (!Files.isRegularFile(errors)) {
            return "LOAD ERRORS: unavailable (no errors.json)";
        }
        String json = Files.readString(errors, StandardCharsets.UTF_8);
        Matcher entries = ERROR_ENTRY.matcher(json);
        StringBuilder line = new StringBuilder("LOAD ERRORS:");
        boolean any = false;
        while (entries.find()) {
            line.append(' ').append(entries.group(1)).append('/').append(entries.group(2))
                    .append('=').append(entries.group(3));
            any = true;
        }
        return any ? line.toString() : "LOAD ERRORS: none";
    }

    /** The {@code LOAD RETRIES} line: the API's counter delta, the window and the per-second rate. */
    private static String retriesLine() throws IOException {
        Optional<long[]> counters = counterValues();
        if (counters.isEmpty() || counters.get()[0] < 0) {
            return "LOAD RETRIES: unavailable (the API's " + LoadRetries.METRIC + " was not scraped)";
        }
        long retries = counters.get()[0];
        double window = counters.get()[1] / 1000.0;
        return String.format(Locale.ROOT, "LOAD RETRIES: %s +%d over %.3fs = %s/s", LoadRetries.METRIC,
                retries, window, LoadRetries.format(window <= 0 ? 0.0 : retries / window));
    }

    /** The counter delta and the window in milliseconds, or empty when the run left no counters. */
    private static Optional<long[]> counterValues() throws IOException {
        Path counters = Path.of("build", "reports", "load-counters.json");
        if (!Files.isRegularFile(counters)) {
            return Optional.empty();
        }
        String json = Files.readString(counters, StandardCharsets.UTF_8);
        Matcher retries = SERVER_RETRIES.matcher(json);
        Matcher window = WINDOW_SECONDS.matcher(json);
        if (!retries.find() || !window.find()) {
            return Optional.empty();
        }
        long windowMillis = Math.round(Double.parseDouble(window.group(1)) * 1000.0);
        return Optional.of(new long[] {Long.parseLong(retries.group(1)), windowMillis});
    }

    /** {@code conflict_retries_per_sec}: -1 when the run could not scrape the API's counter. */
    private static double retryRate() throws IOException {
        Optional<long[]> counters = counterValues();
        if (counters.isEmpty() || counters.get()[0] < 0 || counters.get()[1] <= 0) {
            return -1.0;
        }
        return counters.get()[0] * 1000.0 / counters.get()[1];
    }

    /**
     * {@code summary.json} for the FR-1.28 transfer run (the file the README and the load workflow
     * publish), a separate file for the informational hot-account run, and one per other
     * simulation so a development smoke never overwrites the published numbers.
     */
    private static String summaryFileName(Path runDir) {
        String simulation = runDir.getFileName().toString().toLowerCase(Locale.ROOT);
        if (simulation.startsWith("transfersimulation")) {
            return "summary.json";
        }
        if (simulation.startsWith("hotaccountsimulation")) {
            return "summary-hot-account.json";
        }
        int timestamp = simulation.lastIndexOf('-');
        return "summary-" + (timestamp > 0 ? simulation.substring(0, timestamp) : simulation) + ".json";
    }

    private static GeneralStats generalStats(LogFileData data, Status status) {
        Option<GeneralStats> stats = data.requestGeneralStats(Option.empty(), Option.empty(), Option.apply(status));
        return stats.isEmpty() ? null : stats.get();
    }

    private static int percentile(GeneralStats stats, double percentile) {
        Object value = stats.percentile().apply(percentile);
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static LogFileData read(Path simulationLog) {
        if (!Files.isRegularFile(simulationLog)) {
            throw new IllegalStateException("no Gatling run log at " + simulationLog
                    + "; run ./gradlew :loadtest:gatlingRun --simulation=… first");
        }
        return new LogFileReader(simulationLog.toFile(), GatlingConfiguration.load()).read();
    }

    /** The newest run directory (the directory names embed the Gatling timestamp). */
    private static Path newestRun(Path reportRoot) throws IOException {
        if (!Files.isDirectory(reportRoot)) {
            throw new IllegalStateException("no Gatling reports under " + reportRoot);
        }
        try (Stream<Path> children = Files.list(reportRoot)) {
            return children
                    .filter(Files::isDirectory)
                    .max(Comparator.comparingLong(path -> path.toFile().lastModified()))
                    .orElseThrow(() -> new IllegalStateException("no Gatling reports under " + reportRoot));
        }
    }

    private static String gitSha() {
        String github = System.getenv("GITHUB_SHA");
        if (github != null && !github.isBlank()) {
            return github;
        }
        try {
            Process process = new ProcessBuilder("git", "rev-parse", "HEAD")
                    .redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return process.waitFor() == 0 && !output.isEmpty() ? output : "unknown";
        } catch (IOException failure) {
            return "unknown";
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return "unknown";
        }
    }

    /** The nine FR-1.28 fields. */
    private record Summary(double transfersPerSec, int p50Ms, int p95Ms, int p99Ms, double errorRate,
                           double conflictRetriesPerSec, String jvm, String cpu, String gitSha) {

        String toJson() {
            return """
                    {
                      "transfers_per_sec": %.2f,
                      "p50_ms": %d,
                      "p95_ms": %d,
                      "p99_ms": %d,
                      "error_rate": %.4f,
                      "conflict_retries_per_sec": %.4f,
                      "jvm": "%s",
                      "cpu": "%s",
                      "git_sha": "%s"
                    }
                    """.formatted(transfersPerSec, p50Ms, p95Ms, p99Ms, errorRate, conflictRetriesPerSec,
                    escape(jvm), escape(cpu), escape(gitSha));
        }

        private static String escape(String value) {
            return value.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }
}
