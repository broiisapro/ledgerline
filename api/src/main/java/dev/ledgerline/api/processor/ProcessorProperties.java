package dev.ledgerline.api.processor;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The processor adapter selection (decision K17): {@code ledgerline.processor.mode=embedded|http},
 * the simulator's base URL for HTTP mode, and the connect/read timeouts.
 *
 * <p>Embedded mode runs the simulator engine in-process with the api's injected {@code Clock} and
 * the {@code processor-sim.*} settings from {@code application-payments.yaml} (the same keys the
 * sim app uses). HTTP mode talks to {@code /sim/v1} on the simulator service.
 */
@ConfigurationProperties("ledgerline.processor")
public record ProcessorProperties(Mode mode, URI baseUrl, Duration connectTimeout, Duration readTimeout) {

    public enum Mode {
        EMBEDDED,
        HTTP
    }

    public ProcessorProperties {
        mode = mode == null ? Mode.EMBEDDED : mode;
        baseUrl = baseUrl == null ? URI.create("http://localhost:8081") : baseUrl;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout;
        readTimeout = readTimeout == null ? Duration.ofSeconds(10) : readTimeout;
    }
}
