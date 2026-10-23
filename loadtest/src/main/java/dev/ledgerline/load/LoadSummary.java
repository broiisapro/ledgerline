package dev.ledgerline.load;

import io.gatling.charts.stats.GeneralStats;
import io.gatling.charts.stats.LogFileData;
import io.gatling.charts.stats.LogFileReader;
import io.gatling.commons.stats.KO$;
import io.gatling.commons.stats.OK$;
import io.gatling.commons.stats.Status;
import io.gatling.core.config.GatlingConfiguration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import scala.Option;

/**
 * Writes {@code build/reports/summary.json} and prints the {@code LOAD RESULT} line from the newest
 * Gatling run (FR-1.28), and is the {@code writeLoadSummary} task's main class. The numbers come
 * from Gatling's own run log through {@code LogFileReader}, so the summary always agrees with the
 * HTML report and the assertions that decided the build:
 *
 * <ul>
 *   <li>{@code transfers_per_sec}: successful responses divided by the injection window;
 *   <li>{@code p50_ms}/{@code p95_ms}/{@code p99_ms}: response-time percentiles over successful
 *       responses (Gatling's percentiles);
 *   <li>{@code error_rate}: failed responses over all responses, in percent;
 *   <li>{@code conflict_retries_per_sec}: 409/503 responses recorded by the simulation's own
 *       counters (the idempotency filter retries server-side, so only the client-visible conflicts
 *       can be counted) divided by the injection window;
 *   <li>{@code jvm}, {@code cpu}, {@code git_sha}: the environment the numbers were measured in, so
 *       the README can say where they were taken.
 * </ul>
 *
 * <p>Run with {@code ./gradlew :loadtest:gatlingRun --simulation=…}: the task is wired as a
 * finalizer, so it also writes the summary when Gatling fails an assertion.
 */
public final class LoadSummary {

    private static final Pattern CONFLICTS = Pattern.compile("\"conflict_responses\"\\s*:\\s*(\\d+)");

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
        long conflicts = conflicts();

        Summary summary = new Summary(
                successes / durationSeconds,
                ok == null ? 0 : percentile(ok, 50.0),
                ok == null ? 0 : percentile(ok, 95.0),
                ok == null ? 0 : percentile(ok, 99.0),
                total == 0 ? 0.0 : 100.0 * failures / total,
                conflicts / durationSeconds,
                System.getProperty("java.vm.name") + " " + System.getProperty("java.version"),
                System.getProperty("os.name") + " " + System.getProperty("os.arch") + " ("
                        + Runtime.getRuntime().availableProcessors() + " cores)",
                gitSha());

        Path summaryFile = Path.of("build", "reports", summaryFileName(runDir));
        Files.createDirectories(summaryFile.toAbsolutePath().getParent());
        Files.writeString(summaryFile, summary.toJson(), StandardCharsets.UTF_8);

        System.out.printf(Locale.ROOT, "LOAD RESULT: transfers/s=%.1f p99_ms=%d errors=%.2f%%%n",
                summary.transfersPerSec(), summary.p99Ms(), summary.errorRate());
        System.out.println("Load summary written to " + summaryFile.toAbsolutePath());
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

    private static long conflicts() throws IOException {
        Path counters = Path.of("build", "reports", "load-counters.json");
        if (!Files.isRegularFile(counters)) {
            return 0;
        }
        Matcher matcher = CONFLICTS.matcher(Files.readString(counters));
        return matcher.find() ? Long.parseLong(matcher.group(1)) : 0;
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
