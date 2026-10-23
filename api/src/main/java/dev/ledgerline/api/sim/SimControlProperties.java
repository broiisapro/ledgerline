package dev.ledgerline.api.sim;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Demo-mode simulator controls (Epic 08, FR-1.29). {@code ledgerline.sim.enabled} is bound from
 * {@code LEDGERLINE_DEMO_MODE} in {@code application-sim.yaml}; when it is on, {@code TimeConfig}
 * builds the offsettable demo clock, {@code /sim-control/*} exists and the simulator console is
 * usable. It is off by default so a plain API deployment has no demo surface at all.
 *
 * <p>{@code webhook-sink-url} is the optional control surface of the reference webhook consumer
 * (for example {@code http://webhook-sink:8090} in compose). When it is set, every clock advance
 * also moves the sink's signature-verification clock (decision K45); when it is blank the control
 * is simply skipped.
 *
 * <p>Registered by {@link SimControlPropertiesConfiguration} so it exists in every configuration:
 * {@code TimeConfig} needs it before the demo-only beans are created.
 */
@ConfigurationProperties(prefix = "ledgerline.sim")
public record SimControlProperties(Boolean enabled, String webhookSinkUrl) {

    public SimControlProperties {
        enabled = enabled != null && enabled;
        webhookSinkUrl = webhookSinkUrl == null || webhookSinkUrl.isBlank() ? null : webhookSinkUrl.strip();
    }
}
