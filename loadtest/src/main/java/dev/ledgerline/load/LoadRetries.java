package dev.ledgerline.load;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the API's own concurrency-retry counter (FR-1.28, decision K48). The idempotency filter
 * retries conflicts server-side, so a client cannot see them; a client-side count of 409/503
 * answers measures exhausted retries, not retries. The authoritative number is the
 * {@code ledgerline_concurrency_retries_total} counter on {@code /actuator/prometheus}, scraped
 * once before and once after the measured window, and divided by that window's length.
 *
 * <p>Scraping is best effort: when the endpoint is unreachable or has no such series the sample is
 * empty and the summary reports the value as unavailable instead of printing a made-up zero.
 */
public final class LoadRetries {

    /** The Micrometer counter behind the API's retry policy. */
    public static final String METRIC = "ledgerline_concurrency_retries_total";

    private static final Pattern SERIES = Pattern.compile(
            "(?m)^" + Pattern.quote(METRIC) + "(?:\\{[^}]*})?[ \\t]+([0-9]+(?:\\.[0-9]*)?(?:[eE][+-]?[0-9]+)?)[ \\t]*$");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** One scrape: the counter value and when it was taken (epoch millis). */
    public record Sample(long retries, long epochMillis) {

        /** The rate over the interval between two samples; zero for a non-positive interval. */
        public double perSecondUntil(Sample later) {
            long elapsedMillis = later.epochMillis - epochMillis;
            long retried = later.retries - retries;
            if (elapsedMillis <= 0 || retried <= 0) {
                return 0.0;
            }
            return retried * 1000.0 / elapsedMillis;
        }
    }

    private LoadRetries() {
    }

    /** The Prometheus endpoint for a load-test base URL, unless {@code LEDGERLINE_LOAD_PROMETHEUS_URL} overrides it. */
    public static String prometheusUrl(String baseUrl) {
        String configured = System.getenv("LEDGERLINE_LOAD_PROMETHEUS_URL");
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        return baseUrl.replaceAll("/+$", "") + "/actuator/prometheus";
    }

    /**
     * Scrapes the counter, or empty when the endpoint is unreachable or lacks the series. The
     * scrape is retried a few times because the "after" sample is taken while the server is still
     * draining the run's last connections; a single refused connection must not turn a measured
     * run into an unavailable metric.
     */
    public static Optional<Sample> scrape(String prometheusUrl) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            Optional<Sample> sample = scrapeOnce(prometheusUrl);
            if (sample.isPresent()) {
                return sample;
            }
            if (attempt < 3) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Sample> scrapeOnce(String prometheusUrl) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(prometheusUrl))
                    .timeout(TIMEOUT)
                    .header("Accept", "text/plain")
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            return parse(response.body()).map(retries -> new Sample(retries, System.currentTimeMillis()));
        } catch (IOException | InterruptedException | IllegalArgumentException failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        }
    }

    /** The value of {@code ledgerline_concurrency_retries_total} in a Prometheus text exposition. */
    public static Optional<Long> parse(String exposition) {
        Matcher matcher = SERIES.matcher(exposition);
        if (!matcher.find()) {
            return Optional.empty();
        }
        return Optional.of(Math.round(Double.parseDouble(matcher.group(1))));
    }

    /** Formats a per-second rate the way the summary reports it. */
    static String format(double perSecond) {
        return String.format(Locale.ROOT, "%.4f", perSecond);
    }
}
