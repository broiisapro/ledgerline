package dev.ledgerline.load;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LoadRetriesTest {

    @Test
    void readsTheCounterFromARealPrometheusExposition() {
        String exposition = """
                # HELP ledgerline_concurrency_retries_total Number of optimistic-concurrency retries
                # TYPE ledgerline_concurrency_retries_total counter
                ledgerline_concurrency_retries_total 17.0
                # HELP ledgerline_postings_committed_total postings
                # TYPE ledgerline_postings_committed_total counter
                ledgerline_postings_committed_total 4096.0
                """;

        assertEquals(17L, LoadRetries.parse(exposition).orElseThrow());
    }

    @Test
    void acceptsTaggedSeriesAndScientificValues() {
        assertEquals(1_234_567L, LoadRetries.parse(
                "ledgerline_concurrency_retries_total{instance=\"api\"} 1.234567E6\n").orElseThrow());
    }

    @Test
    void ignoresTheCreatedSeriesAndOtherMetrics() {
        String exposition = """
                ledgerline_concurrency_retries_created 2026-10-23T12:00:00Z
                other_ledgerline_concurrency_retries_total 99.0
                """;

        assertTrue(LoadRetries.parse(exposition).isEmpty());
    }

    @Test
    void anEndpointWithoutTheSeriesIsUnavailableRatherThanZero() {
        assertTrue(LoadRetries.parse("# TYPE http_server_requests_seconds_count counter\n").isEmpty());
        assertTrue(LoadRetries.parse("").isEmpty());
    }

    @Test
    void derivesTheRateFromTheDeltaAndTheMeasuredWindow() {
        LoadRetries.Sample before = new LoadRetries.Sample(10, 1_000);
        LoadRetries.Sample after = new LoadRetries.Sample(310, 61_000);

        assertEquals(5.0, before.perSecondUntil(after), 1e-9);
        assertFalse(before.perSecondUntil(after) < 0);
        assertEquals(0.0, after.perSecondUntil(before), "a clock that moves backwards is never a negative rate");
        assertEquals(0.0, before.perSecondUntil(before), "a zero-length window has no rate");
    }

    @Test
    void buildsThePrometheusUrlFromTheLoadBaseUrl() {
        assertEquals("http://localhost:18080/actuator/prometheus",
                LoadRetries.prometheusUrl("http://localhost:18080"));
        assertEquals("http://localhost:18080/actuator/prometheus",
                LoadRetries.prometheusUrl("http://localhost:18080/"));
    }
}
