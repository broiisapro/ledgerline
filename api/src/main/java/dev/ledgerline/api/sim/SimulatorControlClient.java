package dev.ledgerline.api.sim;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * The simulator console's HTTP arm (decisions K17, K25): when {@code ledgerline.processor.mode} is
 * {@code http}, {@code /sim-control/*} reaches the simulator service's {@code /sim/v1} through this
 * client instead of touching an in-process engine.
 *
 * <p>Only the three demo controls live here — faults, clock advance and the settlement figure's
 * plumbing — so this is deliberately not the frozen {@code ProcessorClient} port. The JDK
 * {@link HttpClient} and the same snake_case JSON as the adapter are used, and a transport failure
 * is an {@link IllegalStateException} (answered as {@code 500 internal_error}) because a demo
 * control that cannot reach the simulator must not pretend it succeeded.
 */
final class SimulatorControlClient {

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();

    private final URI baseUrl;
    private final Duration readTimeout;
    private final HttpClient http;

    SimulatorControlClient(URI baseUrl, Duration connectTimeout, Duration readTimeout) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.readTimeout = Objects.requireNonNull(readTimeout, "readTimeout");
        this.http = HttpClient.newBuilder()
                .connectTimeout(Objects.requireNonNull(connectTimeout, "connectTimeout"))
                .build();
    }

    SimFaults faults() {
        return read(call("GET", "/sim/v1/faults", null), SimFaults.class);
    }

    SimFaults updateFaults(SimFaults faults) {
        return read(call("PUT", "/sim/v1/faults", faults), SimFaults.class);
    }

    /** Reads the simulator's current time, so startup only ever moves it forward. */
    Instant clock() {
        return Instant.parse(read(call("GET", "/sim/v1/clock", null), ClockNowBody.class).now());
    }

    /** Forwards a clock advance; answers the simulator's new time. */
    Instant advanceClock(long durationSeconds) {
        ClockBody clock = read(call("POST", "/sim/v1/clock/advance",
                new AdvanceBody(durationSeconds)), ClockBody.class);
        return Instant.parse(clock.now());
    }

    private byte[] call(String method, String path, Object body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(baseUrl.resolve(path)).timeout(readTimeout);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("the simulator answered " + response.statusCode()
                        + " for " + method + " " + path);
            }
            return response.body();
        } catch (HttpTimeoutException timeout) {
            throw new IllegalStateException("the simulator did not answer " + method + " " + path
                    + " within " + readTimeout, timeout);
        } catch (ConnectException | UnresolvedAddressException unreachable) {
            throw new IllegalStateException("cannot reach the simulator at " + baseUrl, unreachable);
        } catch (IOException failure) {
            throw new IllegalStateException("the call to the simulator failed: " + method + " " + path, failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("the call to the simulator was interrupted", interrupted);
        }
    }

    private static <T> T read(byte[] body, Class<T> type) {
        try {
            return MAPPER.readValue(body, type);
        } catch (RuntimeException malformed) {
            throw new IllegalStateException("the simulator returned a body the console cannot parse", malformed);
        }
    }

    private record AdvanceBody(long durationSeconds) {
    }

    private record ClockNowBody(String now) {
    }

    private record ClockBody(String now, Long advancedSeconds) {
    }
}
